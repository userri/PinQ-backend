package com.example.pinq_backend.news.client;

import crawlercommons.robots.BaseRobotRules;
import crawlercommons.robots.SimpleRobotRules;
import crawlercommons.robots.SimpleRobotRulesParser;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

/**
 * 언론사 기사 URL 을 가져와도 되는지 robots.txt 로 판정한다. 기사 페이지를 받기 전에 끝나므로
 * 생성 비용과 무관하다.
 *
 * <p>판정 기준 (docs/decisions/2026-12-08-publisher-article-collection.md):
 * <ol>
 *   <li>PinQBot 에게 그 경로를 금지했으면 {@link Decision#ROBOTS_DENIED}.</li>
 *   <li>AI 용도 수집기({@link #AI_AGENTS}) 중 하나라도 그 경로를 금지했으면 {@link Decision#AI_OPT_OUT}.
 *       PinQ 는 본문을 LLM 에 넣으므로 AI 이용을 거부한 사이트의 의사를 따른다.
 *       AI 수집기를 이름으로 적지 않은 사이트는 {@code *} 규칙이 그대로 적용된다.</li>
 * </ol>
 *
 * <p>robots.txt 응답 처리는 RFC 9309 를 따른다: 4xx 는 제한 없음, 5xx·연결 실패는 전부 금지.
 * 결과는 호스트별로 {@link #TTL} 동안 메모리에 둔다(연결 실패는 {@link #FAILURE_TTL}).
 */
@Slf4j
@Component
public class PublisherAccessPolicy {

    /** 수집기 이름. robots.txt 판정과 HTTP User-Agent 에 같은 이름을 쓴다 — 위장하지 않는다. */
    public static final String AGENT_NAME = "pinqbot";
    public static final String USER_AGENT = "PinQBot/1.0 (+https://finq.duckdns.org)";

    /**
     * AI 학습·검색·응답 생성용 수집기. 사이트가 이 중 하나라도 막았으면 AI 이용 거부로 본다.
     * img2dataset·Omgili·Webz.io·Diffbot 은 AI 데이터셋 수집기라 함께 넣었다
     * (예: 이데일리는 GPTBot 은 따로 적지 않고 이들 묶음과 Bytespider 를 막는다).
     */
    static final List<String> AI_AGENTS = List.of(
            "gptbot", "chatgpt-user", "oai-searchbot",
            "claudebot", "claude-user", "claude-searchbot", "anthropic-ai",
            "ccbot", "google-extended", "applebot-extended",
            "perplexitybot", "perplexity-user", "bytespider", "meta-externalagent",
            "cohere-ai", "deepseekbot", "img2dataset", "omgilibot", "webzio-extended", "diffbot");

    static final Duration TTL = Duration.ofHours(24);
    static final Duration FAILURE_TTL = Duration.ofHours(1);
    private static final int TIMEOUT_MS = 3_000;

    public enum Decision { ALLOWED, ROBOTS_DENIED, AI_OPT_OUT }

    private record CachedRules(BaseRobotRules own, List<BaseRobotRules> ai, Instant expiresAt) {}

    private final Map<String, CachedRules> cache = new ConcurrentHashMap<>();
    private final SimpleRobotRulesParser parser = new SimpleRobotRulesParser();
    private final Clock clock;

    public PublisherAccessPolicy(Clock clock) {
        this.clock = clock;
    }

    /** URL 형식이 잘못됐거나 http(s) 가 아니면 ROBOTS_DENIED. */
    public Decision check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            return Decision.ROBOTS_DENIED;
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return Decision.ROBOTS_DENIED;
        }
        String origin = scheme.toLowerCase() + "://" + uri.getHost().toLowerCase()
                + (uri.getPort() > 0 ? ":" + uri.getPort() : "");

        Instant now = clock.instant();
        CachedRules rules = cache.get(origin);
        if (rules == null || now.isAfter(rules.expiresAt())) {
            rules = load(origin, now);
            cache.put(origin, rules);
        }
        return decide(rules, url);
    }

    private CachedRules load(String origin, Instant now) {
        String robotsUrl = origin + "/robots.txt";
        try {
            Connection.Response res = Jsoup.connect(robotsUrl)
                    .userAgent(USER_AGENT)
                    .timeout(TIMEOUT_MS)
                    .ignoreHttpErrors(true)
                    .ignoreContentType(true)
                    .maxBodySize(512 * 1024)
                    .execute();
            return parse(robotsUrl, res.statusCode(), res.bodyAsBytes(), res.contentType(), now.plus(TTL));
        } catch (Exception e) {
            log.info("robots.txt 를 받지 못해 이 호스트는 수집하지 않는다. url={}, error={}",
                    robotsUrl, e.getMessage());
            return disallowAll(now.plus(FAILURE_TTL));
        }
    }

    /** robots.txt 응답 하나를 판정 규칙으로 바꾼다 (RFC 9309 §2.3.1). */
    CachedRules parse(String robotsUrl, int status, byte[] body, String contentType, Instant expiresAt) {
        if (status >= 200 && status < 300) {
            byte[] content = body == null ? new byte[0] : body;
            String type = contentType == null ? "text/plain" : contentType;
            BaseRobotRules own = parser.parseContent(robotsUrl, content, type, List.of(AGENT_NAME));
            List<BaseRobotRules> ai = AI_AGENTS.stream()
                    .map(agent -> (BaseRobotRules) parser.parseContent(
                            robotsUrl, content, type, List.of(agent)))
                    .toList();
            return new CachedRules(own, ai, expiresAt);
        }
        if (status >= 400 && status < 500) {
            BaseRobotRules all = new SimpleRobotRules(SimpleRobotRules.RobotRulesMode.ALLOW_ALL);
            return new CachedRules(all, List.of(), expiresAt);
        }
        return disallowAll(expiresAt);
    }

    static Decision decide(CachedRules rules, String url) {
        if (!rules.own().isAllowed(url)) return Decision.ROBOTS_DENIED;
        for (BaseRobotRules ai : rules.ai()) {
            if (!ai.isAllowed(url)) return Decision.AI_OPT_OUT;
        }
        return Decision.ALLOWED;
    }

    /** 테스트용: robots.txt 본문을 주고 판정만 한다. */
    Decision decideFor(String url, int status, String robotsTxt) {
        String robotsUrl = URI.create(url).resolve("/robots.txt").toString();
        byte[] body = robotsTxt == null ? null : robotsTxt.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return decide(parse(robotsUrl, status, body, "text/plain", clock.instant().plus(TTL)), url);
    }

    private static CachedRules disallowAll(Instant expiresAt) {
        BaseRobotRules none = new SimpleRobotRules(SimpleRobotRules.RobotRulesMode.ALLOW_NONE);
        return new CachedRules(none, List.of(), expiresAt);
    }
}
