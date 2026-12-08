package com.example.pinq_backend.news.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.pinq_backend.audit.domain.ContentSource;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PublisherArticleScraperTest {

    private static final String PARAGRAPH =
            "한국은행이 기준금리를 연 3.25%로 0.25%포인트 올렸다. 물가 상승 압력이 커지고 가계부채가 늘어난 데 따른 결정이다. ";

    private static String body(int repeat) {
        return PARAGRAPH.repeat(repeat);
    }

    @Test
    @DisplayName("알려진 본문 컨테이너에서 본문을 가져오고 광고·사진 설명은 뺀다")
    void knownContainer_extractsBodyWithoutNoise() {
        String html = "<html><body><div class='menu'>메뉴 경제 정치</div>"
                + "<div id='articleBody'><figure><figcaption>사진 설명</figcaption></figure>"
                + "<p>" + body(4) + "</p><div class='ad'>광고</div></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.source()).isEqualTo(ContentSource.SCRAPED);
        assertThat(result.body()).contains("기준금리").doesNotContain("사진 설명").doesNotContain("광고")
                .doesNotContain("메뉴");
    }

    @Test
    @DisplayName("컨테이너를 모르면 문단이 가장 많이 모인 요소를 고른다")
    void unknownLayout_picksDensestBlock() {
        String html = "<html><body><div class='nav'><a>링크1</a><a>링크2</a></div>"
                + "<div class='x-content'><p>" + body(2) + "</p><p>" + body(2) + "</p></div>"
                + "<div class='list'><p>짧은 목록</p></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.source()).isEqualTo(ContentSource.SCRAPED);
        assertThat(result.body()).contains("기준금리").doesNotContain("링크1").doesNotContain("짧은 목록");
    }

    @Test
    @DisplayName("선택자에 빈 메타 태그가 먼저 걸려도 본문 요소를 찾는다 — 데일리안 형식")
    void emptyMetaMatchedFirst_stillFindsBody() {
        String html = "<html><head><meta itemprop='articleBody' content=''></head><body>"
                + "<div class='news-contents' itemprop='articleBody'><div class='article'><description>"
                + "<p>" + body(2) + "</p><p>" + body(2) + "</p></description></div></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.source()).isEqualTo(ContentSource.SCRAPED);
        assertThat(result.body()).contains("기준금리");
    }

    @Test
    @DisplayName("문단이 표준이 아닌 태그로 감싸여 있어도 문단이 몰린 요소를 고른다")
    void wrappedParagraphs_densestBlockStillWorks() {
        String html = "<html><body><div class='menu'><p>메뉴</p></div><div class='x'><custom>"
                + "<p>" + body(2) + "</p><p>" + body(2) + "</p></custom></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.source()).isEqualTo(ContentSource.SCRAPED);
        assertThat(result.body()).contains("기준금리").doesNotContain("메뉴");
    }

    @Test
    @DisplayName("사이트가 붙인 AI 요약 상자는 본문에서 뺀다 — 뉴스핌 형식")
    void siteAiSummaryBox_isRemoved() {
        String html = "<html><body><section class='contents' itemprop='articleBody'>"
                + "<section class='ai-summary'>AI 핵심 요약 beta 분석 중...</section>"
                + "<p>" + body(4) + "</p></section></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.body()).doesNotContain("AI 핵심 요약").contains("기준금리");
    }

    @Test
    @DisplayName("본문이 너무 짧으면 추출 실패로 보고 description 으로 간다")
    void tooShort_fallsBackToDescription() {
        String html = "<html><body><div id='articleBody'><p>짧다</p></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.hasBody()).isFalse();
        assertThat(result.source()).isEqualTo(ContentSource.DESCRIPTION);
    }

    @Test
    @DisplayName("AI 학습·활용 금지 고지가 있으면 본문을 쓰지 않는다")
    void aiNotice_optOut() {
        String html = "<html><body><div id='articleBody'><p>" + body(4) + "</p></div>"
                + "<footer>&lt;저작권자(c) 연합뉴스, 무단 전재-재배포, AI 학습 및 활용 금지&gt;</footer></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.hasBody()).isFalse();
        assertThat(result.source()).isEqualTo(ContentSource.DESC_AI_OPTOUT);
    }

    @Test
    @DisplayName("붙여 쓴 고지(AI학습 이용 금지)도 잡는다")
    void aiNoticeWithoutSpace_optOut() {
        assertThat(PublisherArticleScraper.AI_NOTICE.matcher("무단전재 및 재배포, AI학습 이용 금지").find()).isTrue();
    }

    @Test
    @DisplayName("무단 전재·재배포 금지만 있으면 본문을 쓴다")
    void reprintNoticeOnly_scraped() {
        String html = "<html><body><div id='articleBody'><p>" + body(4) + "</p></div>"
                + "<footer>ⓒ 경제신문 무단전재 및 재배포 금지</footer></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.source()).isEqualTo(ContentSource.SCRAPED);
    }

    @Test
    @DisplayName("본문은 앞 2000자로 자른다")
    void longBody_isTrimmed() {
        String html = "<html><body><div id='articleBody'><p>" + body(60) + "</p></div></body></html>";

        var result = PublisherArticleScraper.extract(Jsoup.parse(html), "https://x.kr/a");

        assertThat(result.body()).hasSize(PublisherArticleScraper.MAX_CHARS);
    }
}
