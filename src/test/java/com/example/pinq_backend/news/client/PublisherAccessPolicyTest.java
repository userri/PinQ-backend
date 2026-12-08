package com.example.pinq_backend.news.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.pinq_backend.news.client.PublisherAccessPolicy.Decision;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PublisherAccessPolicyTest {

    private final PublisherAccessPolicy policy = new PublisherAccessPolicy(
            Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), ZoneId.of("Asia/Seoul")));

    private static final String ARTICLE = "https://www.example.co.kr/news/article/123";

    @Test
    @DisplayName("일반 규칙만 있고 기사 경로를 막지 않으면 허용")
    void generalRulesOnly_allowed() {
        String robots = "User-agent: *\nDisallow: /search\nDisallow: /ads\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.ALLOWED);
    }

    @Test
    @DisplayName("모든 봇에게 전체를 막으면 ROBOTS_DENIED — n.news.naver.com 이 이 경우다")
    void disallowAll_denied() {
        String robots = "User-agent: *\nDisallow: /\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.ROBOTS_DENIED);
    }

    @Test
    @DisplayName("PinQBot 을 이름으로 막으면 ROBOTS_DENIED (대소문자 무관)")
    void namedPinqBot_denied() {
        String robots = "User-agent: *\nAllow: /\n\nUser-agent: PinQBot\nDisallow: /\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.ROBOTS_DENIED);
    }

    @Test
    @DisplayName("일반 봇은 허용해도 AI 수집기를 막았으면 AI_OPT_OUT")
    void aiBotBlocked_optOut() {
        String robots = "User-agent: *\nDisallow: /search\n\nUser-agent: GPTBot\nDisallow: /\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.AI_OPT_OUT);
    }

    @Test
    @DisplayName("AI 데이터셋 수집기 묶음만 막아도 AI_OPT_OUT — 이데일리 형식")
    void aiDatasetBotGroup_optOut() {
        String robots = "User-agent: AhrefsBot\nUser-agent: Bytespider\nUser-agent: img2dataset\nDisallow: /\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.AI_OPT_OUT);
    }

    @Test
    @DisplayName("AI 와 무관한 SEO 봇만 막았으면 허용")
    void seoBotsOnly_allowed() {
        String robots = "User-agent: AhrefsBot\nUser-agent: SemrushBot\nDisallow: /\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.ALLOWED);
    }

    @Test
    @DisplayName("AI 수집기를 다른 경로에서만 막았으면 기사 경로는 허용")
    void aiBotBlockedElsewhere_allowed() {
        String robots = "User-agent: GPTBot\nDisallow: /premium/\n";
        assertThat(policy.decideFor(ARTICLE, 200, robots)).isEqualTo(Decision.ALLOWED);
    }

    @Test
    @DisplayName("robots.txt 가 없으면(404) 제한 없음 — RFC 9309")
    void notFound_allowed() {
        assertThat(policy.decideFor(ARTICLE, 404, null)).isEqualTo(Decision.ALLOWED);
    }

    @Test
    @DisplayName("robots.txt 가 서버 오류(5xx)면 전부 금지 — RFC 9309")
    void serverError_denied() {
        assertThat(policy.decideFor(ARTICLE, 503, null)).isEqualTo(Decision.ROBOTS_DENIED);
    }

    @Test
    @DisplayName("http(s) 가 아닌 URL 은 받지 않는다")
    void nonHttp_denied() {
        assertThat(policy.check("ftp://example.com/a")).isEqualTo(Decision.ROBOTS_DENIED);
        assertThat(policy.check("not a url")).isEqualTo(Decision.ROBOTS_DENIED);
    }
}
