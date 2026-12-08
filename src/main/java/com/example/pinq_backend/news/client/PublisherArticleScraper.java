package com.example.pinq_backend.news.client;

import com.example.pinq_backend.audit.domain.ContentSource;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

/**
 * 언론사 원래 기사 페이지(검색 API 의 {@code originallink})에서 본문을 가져온다.
 *
 * <p>종전 {@code NaverArticleScraper} 는 robots.txt 가 전면 금지하고 AI 이용을 따로 금지한
 * n.news.naver.com 을 Chrome User-Agent 로 위장해 긁었다. 이를 걷어내고 다음을 지킨다
 * (docs/decisions/2026-12-08-publisher-article-collection.md):
 * <ul>
 *   <li>수집기 이름을 밝힌다 ({@link PublisherAccessPolicy#USER_AGENT}).</li>
 *   <li>robots.txt 가 금지했거나 AI 수집기를 막은 사이트는 받지 않는다.</li>
 *   <li>받은 페이지에 "AI 학습·활용 금지" 고지가 있으면 본문을 쓰지 않는다.
 *       "무단 전재·재배포 금지"는 기사를 옮겨 싣지 말라는 뜻이라 막지 않는다 — PinQ 는 본문을
 *       내보내지 않고 개념 문제와 출처 링크만 낸다.</li>
 * </ul>
 * 본문을 쓰지 못하면 호출측이 검색 API 의 description 으로 생성한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PublisherArticleScraper {

    private static final int TIMEOUT_MS = 5_000;

    /** OpenAI 에 넘길 최대 글자 수 (종전과 같다). */
    static final int MAX_CHARS = 2_000;

    /** 본문으로 인정할 최소 글자 수. 이보다 짧으면 추출 실패로 보고 description 으로 간다. */
    static final int MIN_BODY_CHARS = 200;

    /**
     * AI 이용 금지 고지. 예: "무단 전재-재배포, AI 학습 및 활용 금지", "AI학습 이용 금지".
     * 기사 본문이 AI 규제 법안을 다루며 이 낱말을 쓰는 경우도 걸리지만, 놓치는 쪽보다 낫다.
     */
    static final Pattern AI_NOTICE = Pattern.compile(
            "(AI|인공지능)\\s*(학습|활용|이용|사용)[^.\\n]{0,20}금지", Pattern.CASE_INSENSITIVE);

    /** 국내 언론사 CMS 에서 흔한 본문 컨테이너 (앞에서부터 시도). */
    private static final List<String> BODY_SELECTORS = List.of(
            "[itemprop=articleBody]", "#articleBody", "#article-view-content-div", "#article_body",
            ".article_body", "#articletxt", ".article-body", "#news_body_area", ".news_body",
            "#newsEndContents", "#textBody", ".article_view", "article");

    /**
     * 본문 추출 전에 지우는 요소 — 광고·사진 설명·관련기사·공유 버튼, 사이트가 붙인 AI 요약 상자
     * (뉴스핌 {@code .ai-summary}: 본문 앞에 "AI 핵심 요약 beta 분석 중..."이 섞여 들어왔다) 등.
     */
    private static final String NOISE = "script, style, noscript, iframe, figure, figcaption, aside, nav, "
            + "header, footer, form, button, meta, .ad, .ads, [class*=relate], [class*=share], "
            + "[class*=copyright], [class*=ai-summary], [class*=contentsBanner], .figure";

    public record ArticleFetch(String body, ContentSource source) {
        public boolean hasBody() {
            return body != null;
        }
    }

    private final PublisherAccessPolicy policy;

    /** 기사를 받지 않고 robots 판정만 한다 (호스트별 캐시). 후보 순서를 정할 때 쓴다. */
    public boolean isFetchAllowed(String url) {
        return url != null && policy.check(url) == PublisherAccessPolicy.Decision.ALLOWED;
    }

    /**
     * @return 본문을 얻으면 {@code SCRAPED} 와 본문(앞 {@value #MAX_CHARS}자). 못 얻으면 body=null 과
     *         그 이유 — robots 금지 {@code DESC_ROBOTS}, AI 거부 {@code DESC_AI_OPTOUT},
     *         연결·추출 실패 {@code DESCRIPTION}.
     */
    public ArticleFetch fetch(String url) {
        ContentSource denied = denialOf(url);
        if (denied != null) return new ArticleFetch(null, denied);

        try {
            Connection.Response res = Jsoup.connect(url)
                    .userAgent(PublisherAccessPolicy.USER_AGENT)
                    .timeout(TIMEOUT_MS)
                    .maxBodySize(3 * 1024 * 1024)
                    .execute();
            // 다른 호스트로 넘어갔으면 그쪽 규칙도 본다.
            String finalUrl = res.url().toString();
            if (!finalUrl.equals(url)) {
                ContentSource redirected = denialOf(finalUrl);
                if (redirected != null) return new ArticleFetch(null, redirected);
            }
            return extract(res.parse(), url);
        } catch (Exception e) {
            log.info("기사 본문을 받지 못해 description 으로 생성. url={}, error={}", url, e.getMessage());
            return new ArticleFetch(null, ContentSource.DESCRIPTION);
        }
    }

    private ContentSource denialOf(String url) {
        if (url == null) return ContentSource.DESCRIPTION;
        return switch (policy.check(url)) {
            case ALLOWED -> null;
            case ROBOTS_DENIED -> ContentSource.DESC_ROBOTS;
            case AI_OPT_OUT -> ContentSource.DESC_AI_OPTOUT;
        };
    }

    /** 받은 문서에서 AI 금지 고지를 확인하고 본문을 고른다. */
    static ArticleFetch extract(Document doc, String url) {
        if (AI_NOTICE.matcher(doc.text()).find()) {
            log.info("AI 이용 금지 고지가 있어 본문을 쓰지 않는다. url={}", url);
            return new ArticleFetch(null, ContentSource.DESC_AI_OPTOUT);
        }
        doc.select(NOISE).remove();

        // 같은 선택자가 여러 요소에 걸릴 수 있다 — 데일리안은 <head> 의 메타 태그와 본문 div 가 둘 다
        // itemprop=articleBody 라 첫 요소만 보면 빈 메타에서 멈췄다.
        String body = null;
        outer:
        for (String selector : BODY_SELECTORS) {
            for (Element el : doc.select(selector)) {
                if (el.text().length() >= MIN_BODY_CHARS) {
                    body = el.text();
                    break outer;
                }
            }
        }
        if (body == null) body = densestBlock(doc);
        if (body == null) {
            log.info("본문 위치를 찾지 못해 description 으로 생성. url={}", url);
            return new ArticleFetch(null, ContentSource.DESCRIPTION);
        }
        String trimmed = body.length() > MAX_CHARS ? body.substring(0, MAX_CHARS) : body;
        return new ArticleFetch(trimmed, ContentSource.SCRAPED);
    }

    /**
     * 알려진 컨테이너가 없을 때: 문단이 가장 많이 몰린 요소.
     * 각 &lt;p&gt;(20자 이상)의 글자 수를 부모에 전부, 조부모에 절반 더한다 — 문단이 표준이 아닌
     * 태그로 한 번 더 감싸인 경우(데일리안 {@code <description>})에도 컨테이너가 점수를 받는다.
     * &lt;br&gt; 로 줄을 나눈 기사를 위해 요소의 직접 텍스트도 더한다.
     * 메뉴·목록은 짧은 링크 텍스트라 점수가 거의 쌓이지 않는다.
     */
    static String densestBlock(Document doc) {
        if (doc.body() == null) return null;
        java.util.Map<Element, Integer> score = new java.util.HashMap<>();
        for (Element p : doc.body().select("p")) {
            int len = p.ownText().length();
            if (len < 20) continue;
            Element parent = p.parent();
            if (parent == null) continue;
            score.merge(parent, len, Integer::sum);
            if (parent.parent() != null) score.merge(parent.parent(), len / 2, Integer::sum);
        }
        for (Element el : doc.body().select("div, section, article, td")) {
            int own = el.ownText().length();
            if (own >= 100) score.merge(el, own, Integer::sum);
        }
        return score.entrySet().stream()
                .filter(e -> e.getValue() >= MIN_BODY_CHARS)
                .max(java.util.Map.Entry.comparingByValue())
                .map(e -> e.getKey().text())
                .filter(text -> text.length() >= MIN_BODY_CHARS)
                .orElse(null);
    }
}
