package com.example.pinq_backend.quiz.service;

import com.example.pinq_backend.article.domain.Category;
import com.example.pinq_backend.article.domain.NewsArticle;
import com.example.pinq_backend.article.repository.NewsArticleRepository;
import com.example.pinq_backend.audit.QuizGenerationAttemptRecorder;
import com.example.pinq_backend.audit.domain.AttemptReason;
import com.example.pinq_backend.audit.domain.AttemptStage;
import com.example.pinq_backend.audit.domain.ContentSource;
import com.example.pinq_backend.news.client.GenerationOutcome;
import com.example.pinq_backend.news.client.NaverNewsClient;
import com.example.pinq_backend.news.client.PublisherArticleScraper;
import com.example.pinq_backend.news.client.OpenAIQuizClient;
import com.example.pinq_backend.news.client.QuizSimilarityChecker;
import com.example.pinq_backend.news.dto.GeneratedQuizDto;
import com.example.pinq_backend.news.dto.NaverNewsItem;
import com.example.pinq_backend.quiz.domain.Choice;
import com.example.pinq_backend.quiz.domain.Quiz;
import com.example.pinq_backend.quiz.dto.AxisLabelResponse;
import com.example.pinq_backend.quiz.repository.QuizRepository;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 뉴스 기반 퀴즈 자동 생성 서비스.
 *
 * 흐름:
 *  1. 카테고리별 검색 키워드 목록을 순서대로 시도해 네이버 뉴스 API 호출
 *  2. OpenAI API로 뉴스 → 4지선다 퀴즈 변환
 *  3. NewsArticle + Quiz + Choice를 DB에 저장
 *
 * 카테고리당 퀴즈 1개, 총 4개 생성 (INTEREST_RATE / EXCHANGE_RATE / STOCK / REAL_ESTATE).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuizGenerationService {

    /**
     * 카테고리 → 네이버 검색 키워드 목록.
     * 앞 키워드에서 퀴즈 생성에 전부 실패하면 다음 키워드로 자동 폴백한다.
     * REAL_ESTATE는 "부동산" 단독 키워드가 무관 기사를 많이 섞어오므로
     * 더 구체적인 키워드들을 우선 배치했다.
     */
    private static final Map<Category, List<String>> CATEGORY_KEYWORDS = Map.of(
            // INTEREST_RATE 키워드 보강(2026-07-11): "금리" 광범위 키워드가 시황·임명 기사를
            // 끌어와 무관 기사 유입 + 유사 중복 85.7%(172개 분석)의 원인이었음.
            // 구체적 키워드를 앞에 배치하고 "금리" 단독은 최후 폴백으로 유지.
            // "금리 인상" 같은 방향성 키워드는 금리 사이클이 바뀌면 빈 검색이 되므로 제외.
            Category.INTEREST_RATE, List.of("기준금리", "한국은행 금리", "예금 금리", "채권 금리", "대출 금리", "금리"),
            // EXCHANGE_RATE 키워드 개편(2026-08-18): 종전 4개가 전부 '가격·시장 이름'이라 외환 마감
            // 시황을 불러왔고, 그건 SKIP 기준 "사건의 단순 수치(금액)"에 정확히 걸린다. 8/17~8/18
            // 실측 SKIP율: 원달러 환율 65% / 외환시장 69% / 달러 환율 78% / "환율" 단독 100%(14건 전량).
            // 같은 이틀 STOCK "코스피"가 36% 였다. 사흘 연속 정기 회차 실패의 원인이 프롬프트가 아니라
            // 여기임을 손실 집계로 확인했다(LLM_SKIP 이 EXCHANGE_RATE 탈락의 85%).
            //  - "환율" 단독 제거: 전량 SKIP 이면서 무관 기사 유입원이다(건국대 취업 지원·하나투어
            //    임원퇴직금이 이 검색으로 들어왔다). 최후 폴백이라 제일 급할 때 도는데 수확이 0 이다.
            //  - 순서는 실측 SKIP율 오름차순.
            //  - 뒤 3개는 개념·제도 키워드다. STOCK 이 2026-07-18 에 쓴 처방과 같다 — 시황이 도배하는
            //    날에도 평시 기사를 반환해 풀 퇴화를 완충한다.
            //  - 방향성 키워드("환율 상승")는 제외. 사이클이 바뀌면 빈 검색이 된다(INTEREST_RATE 선례).
            // 직접 측정(2026-08-18): 네이버 API Hub 를 키워드별로 직접 호출해 상위 10건 제목을
            // 시황/무관/개념·제도로 육안 분류했다. LLM 은 태우지 않았다. 상세는 quality-audit-log.md.
            //  - "환헤지" 제거: 반환 10건 중 제목에 '환헤지'가 든 게 0건이다. 일본 국채금리·펀드
            //    순자산 기사만 왔다 — 매칭 자체가 안 된다. 운영 SKIP율로는 볼 수 없었다(뒤쪽 키워드라
            //    표본이 안 쌓인다).
            //  - "달러 환율" 제거: 무관 6/10 으로 "원달러 환율"의 열화판이다(실측 SKIP 78% 와 일치).
            //  - "원화 국제화"(개념 8/10)·"통화스와프"(6/10) 투입. 개념 밀도가 현행 어느 키워드보다 높다.
            Category.EXCHANGE_RATE, List.of("원달러 환율", "외환시장", "원화 국제화",
                                            "외환보유액", "통화스와프", "기축통화"),
            // STOCK 폴백 보강(2026-07-18): 급변동일엔 "코스피/주가/증시"가 시황·급락
            // 기사로 도배돼 전량 SKIP → 4/5 발행 사고. 개념성 키워드는 급변동일에도
            // 평시 기사를 반환하므로 뒤에 배치해 풀 퇴화를 완충한다.
            // 직접 측정(2026-08-18): "배당"(관련 3/10 — 문화마을·사기수사·대만 총통)·"공모주"(2/10 —
            // 축구감독·편의점)·"ETF"(관련 5/10, 대부분 비트코인 ETF)·"주가"(5/10)를 빼고, 제도·거버넌스
            // 키워드로 갈았다. "코스닥 지수"는 후보였으나 10/10 이 마감 시황이라 탈락시켰다.
            Category.STOCK,         List.of("코스피", "증시", "주주환원", "자사주 소각", "상장폐지", "공매도"),
            // 직접 측정(2026-08-18): "부동산" 단독은 10건 중 6건이 정치 기사(용산공원·당대표)였다.
            // 제도 키워드로 대체 — 임대차보호법 8/10(보증금 반환·계약 해지 기준), DSR 규제 9/10
            // (총량규제·주담대 한도), 종합부동산세 8/10(세제개편·보유세).
            // "재건축 규제"는 관련 9/10 이지만 전량이 정치인 발언 기사라 탈락시켰다.
            Category.REAL_ESTATE,   List.of("주택담보대출", "아파트 매매", "전세",
                                            "임대차보호법", "DSR 규제", "종합부동산세"),
            // INFLATION(2026-07-11 신설): 생활 밀착 소재로 뉴스 풀이 매일 풍부.
            // 직접 측정(2026-08-18): "물가 상승"(관련 3/10)·"물가" 단독(3/10)은 지역·정치 기사를
            // 끌어온다. 대체 후보 중 "소비자물가지수"(1/10)·"생산자물가"(0/10)는 오히려 전량이
            // 환율·국채 시황이었다 — 좁은 지표명이 그날 거시 헤드라인에 흡수된다.
            // 개념 키워드가 유일하게 살아남았다: 디플레이션 6/10, 물가안정목표 5/10.
            Category.INFLATION,     List.of("소비자물가", "인플레이션", "디플레이션", "물가안정목표")
    );

    /** 카테고리당 키워드별 후보 뉴스 개수 */
    private static final int NEWS_FETCH_COUNT = 10;

    /**
     * 생성·검증 프롬프트에 "이미 출제된 문제"로 주입할 이력 기간 (일).
     * 같은 카테고리의 최근 문항을 모델에게 보여줘 같은 개념의 재출제를 회피시킨다.
     * 카테고리당 하루 1문항이므로 30일 ≈ 문항 30개 ≈ 프롬프트 +1천 토큰 수준 (비용 무시 가능).
     */
    private static final int PROMPT_HISTORY_DAYS = 30;

    /**
     * 저장 전 렉시컬 유사도 검사 대상 이력 기간 (일).
     * 프롬프트 주입보다 길게 잡는 이유: 검사 비용이 0이라 기간을 늘려도 손해가 없고,
     * 운영 데이터에서 한 달 이상 간격을 두고 같은 문제가 재출제된 사례가 확인됐기 때문.
     */
    private static final int DEDUP_HISTORY_DAYS = 60;

    /**
     * 저장 전 keyword 용어(콜론 앞 소재) 재사용 차단 기간 (일) — 같은 카테고리 한정.
     *
     * 근거(2026-08-03 코퍼스 검증): "가계대출 총량 규제"가 7/30·7/31·8/2 사흘새 3회 출제 —
     * 질문 문장만 나열하는 30일 이력 주입으로는 문장이 다른 같은 소재를 못 막았다.
     * 렉시컬 검사도 문장 단위라 동일하게 통과시켰다. 용어 축의 결정적 차단이 필요하다.
     * 7일로 잡으면 본원 용어(아래 예외)를 제외한 오탐이 코퍼스 전체에서 0건.
     */
    private static final int TERM_GUARD_DAYS = 7;

    /**
     * 용어 가드 예외 — 카테고리 본원(뼈대) 용어.
     * "환율"·"기준금리"류는 그 카테고리 문항 다수의 keyword 로 반복될 수밖에 없고,
     * 실제 코퍼스에서 14일 내 4~5회 재사용됐지만 검수상 소재 중복이 아니었다.
     * 이런 용어의 재사용은 정상이므로 차단하지 않는다.
     */
    private static final Set<String> TERM_GUARD_EXEMPT = Set.of(
            "금리", "기준금리", "환율", "주식", "증시", "부동산", "물가", "인플레이션");

    private static final DateTimeFormatter PUB_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", Locale.ENGLISH);

    private final NaverNewsClient naverNewsClient;
    private final PublisherArticleScraper articleScraper;
    private final OpenAIQuizClient openAIQuizClient;
    private final QuizRepository quizRepository;
    private final NewsArticleRepository newsArticleRepository;
    private final Clock clock;
    private final QuizSimilarityChecker similarityChecker;
    private final com.example.pinq_backend.quiz.repository.TrialQuizRepository trialQuizRepository;
    private final com.fasterxml.jackson.databind.ObjectMapper trialObjectMapper;
    private final QuizGenerationAttemptRecorder attemptRecorder;

    /**
     * 회차 구분. 시각으로 추측하지 않는다 — 정기 회차가 늦어지면 오분류된다.
     * 진입점이 다르므로 자기가 어느 쪽인지 알고 있다.
     */
    /**
     * {@code generateTodayQuizzes()} (정기 진입점) 이 낸 산출물이라는 뜻이지, "06:00 스케줄
     * 실행"이라는 뜻이 아니다. {@code ensureTodayQuizzes()} 의 전량 복구 경로도 결국
     * {@code generateTodayQuizzes()} 를 호출하므로 그 결과도 REGULAR 로 기록된다 — 설계
     * 의도대로다(진입점 기준이지 시각 기준이 아니다).
     */
    private static final String RUN_REGULAR = "REGULAR";
    private static final String RUN_BACKFILL = "BACKFILL";

    /**
     * 부분 누락 백필 마감 시각. 이 시각 이후에는 일부 카테고리가 비어 있어도 채우지 않는다.
     *
     * 이유: 늦게 추가된 문제는 이미 그날 풀이를 끝낸 사용자를 소급으로 "미완료"로
     * 만들 수 있고(만점 판정이 그날 문제 수 기준), 접근 가능한 사용자도 적어
     * 형평성·정답률 데이터가 왜곡된다. 아침 이른 시간(대부분 풀이 전)의 일시 장애
     * 복구만 허용한다. (2026-07-18 STOCK 4/5 발행 사례에서 도출)
     */
    private static final java.time.LocalTime PARTIAL_BACKFILL_CUTOFF = java.time.LocalTime.of(8, 30);

    /**
     * 자가치유 가드 (매시 10분 실행).
     *  - 오늘 퀴즈가 하나도 없으면: 전체 생성 (정기 생성 시각의 서버 다운·API 장애 복구)
     *  - 일부 카테고리만 비었으면: 08:30 이전에 한해 누락분만 백필
     *  - 그 외: no-op
     */
    @Transactional
    public int ensureTodayQuizzes() {
        LocalDate today = LocalDate.now(clock);
        List<Quiz> existing = quizRepository.findAllByQuizDate(today);

        if (existing.isEmpty()) {
            log.info("오늘({}) 퀴즈가 없어 가드가 생성을 시작한다", today);
            return generateTodayQuizzes();
        }

        // 부분 누락(일부 카테고리 실패) — 마감 시각 이전에만 누락분을 채운다
        Set<Category> present = existing.stream()
                .map(Quiz::getCategory)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        List<Category> missing = java.util.Arrays.stream(Category.values())
                .filter(c -> !present.contains(c))
                .toList();
        if (missing.isEmpty()) return 0;

        java.time.LocalTime now = java.time.LocalTime.now(clock);
        if (now.isAfter(PARTIAL_BACKFILL_CUTOFF)) {
            return 0; // 늦은 백필은 소급 피해가 커서 그날은 결손으로 확정
        }

        log.info("오늘({}) 부분 누락 백필 시작. missing={}", today, missing);
        DedupHistory history = loadDedupHistory(today);
        // 오늘 이미 사용된 기사 URL 재사용 방지
        Set<String> usedUrls = existing.stream()
                .map(q -> q.getArticle() != null ? q.getArticle().getUrl() : null)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());

        int generated = 0;
        for (Category category : missing) {
            try {
                if (generateQuizForCategory(category, today, usedUrls, history, RUN_BACKFILL)) generated++;
            } catch (Exception e) {
                log.error("부분 백필 중 카테고리 {} 생성 예외", category, e);
            }
        }
        log.info("부분 누락 백필 완료. 성공={}/{}", generated, missing.size());
        return generated;
    }

    /**
     * 오늘의 퀴즈 4개를 생성·저장한다.
     * 이미 오늘 퀴즈가 있으면 삭제 후 재생성한다 (수동 재실행 지원).
     */
    @Transactional
    public int generateTodayQuizzes() {
        LocalDate today = LocalDate.now(clock);
        log.info("퀴즈 생성 시작. date={}", today);

        // 오늘 기존 퀴즈 삭제 (재실행 시 중복 방지)
        List<Quiz> existing = quizRepository.findAllByQuizDate(today);
        if (!existing.isEmpty()) {
            quizRepository.deleteAll(existing);
            log.info("기존 퀴즈 {} 개 삭제", existing.size());
        }

        // 중복 방지 이력 로드. 오늘 퀴즈 삭제 '이후'에 조회해야
        // 수동 재실행 시 방금 지운 오늘 퀴즈와 자기 자신이 충돌하지 않는다.
        DedupHistory history = loadDedupHistory(today);

        // 카테고리 간 중복 기사 방지: 이번 생성 사이클에서 사용된 URL을 추적
        Set<String> usedUrls = new HashSet<>();

        int generatedCount = 0;
        for (Category category : Category.values()) {
            try {
                boolean success = generateQuizForCategory(category, today, usedUrls, history, RUN_REGULAR);
                if (success) generatedCount++;
            } catch (Exception e) {
                log.error("카테고리 {} 퀴즈 생성 중 예외 발생", category, e);
            }
        }

        log.info("퀴즈 생성 완료. 성공={}/{}", generatedCount, Category.values().length);
        return generatedCount;
    }

    /**
     * 특정 카테고리의 퀴즈 1개를 생성한다.
     * 키워드 목록을 순서대로 시도하고, 한 키워드에서 모든 후보가 실패하면 다음 키워드로 넘어간다.
     *
     * @param usedUrls 이미 다른 카테고리에서 사용된 기사 URL 집합 (중복 기사 방지)
     * @param history  최근 출제 이력 (프롬프트 주입용 + 저장 전 렉시컬 검사용)
     * @return 성공 여부
     */
    private boolean generateQuizForCategory(
            Category category,
            LocalDate today,
            Set<String> usedUrls,
            DedupHistory history,
            String runWindow
    ) {
        List<String> keywords = CATEGORY_KEYWORDS.getOrDefault(
                category, List.of(category.getDisplayName())
        );

        // 이 카테고리의 최근 문항 + 오늘 이미 생성된 문항(타 카테고리 포함).
        // 오늘 생성분을 넣는 이유: 같은 날 두 카테고리가 같은 개념을 내는 사례가
        // 운영 데이터에서 확인됐기 때문 (예: 기준금리→주담대 금리 경로가 하루 2회).
        List<String> promptHistory = history.promptQuestionsFor(category);

        // 이 카테고리에서 이번 사이클에 이미 시도했다 실패한 기사 URL.
        //
        // 키워드 목록이 서로 겹쳐(예: INFLATION 의 "물가 상승"·"물가") 같은 기사가 여러 키워드의
        // 검색 결과에 함께 들어온다. usedUrls 는 '저장에 성공한' 기사만 담으므로(아래 usedUrls.add
        // 는 save 직후에만 실행) 실패한 기사는 다음 키워드 루프에서 스크래핑·LLM 호출까지 그대로
        // 반복됐다. 2026-08-12 실측: INFLATION 94회 시도 = 서로 다른 기사 51건(1.8배),
        // EXCHANGE_RATE 53회 = 26건(2.0배). 재시도로 성공한 사례는 로그상 0건이다 —
        // SKIP 사유가 기사 속성(카테고리 부적합·사설·소재 중복)이라 검색 키워드가 바뀌어도
        // 같은 판정이 나오기 때문이다. 즉 순수 낭비이며 발행 수에는 영향이 없다.
        //
        // 범위를 이 메서드 호출(= 카테고리 × 사이클)로 한정하는 이유:
        //  - 카테고리를 넘겨 공유하면 안 된다. "이 기사는 INFLATION 과 무관" 판정이 EXCHANGE_RATE
        //    에서도 유효하다는 보장이 없다(슬롯마다 판정이 다르다).
        //  - 날짜를 넘겨 캐시하면 안 된다. 06:04 에 실패한 기사가 07:10 백필에서 통과한 사례가
        //    있다(기사 풀·이력이 갱신되므로 재평가 기회를 남긴다).
        // 설계: docs/superpowers/specs/2026-08-12-concept-saturation-design.md ⓐ
        Set<String> triedUrls = new HashSet<>();

        for (String keyword : keywords) {
            List<NaverNewsItem> newsItems = naverNewsClient.search(keyword, NEWS_FETCH_COUNT);

            if (newsItems.isEmpty()) {
                log.warn("뉴스 검색 결과 없음. category={}, keyword={}", category, keyword);
                continue; // 다음 키워드로
            }

            for (NaverNewsItem item : fullTextFirst(newsItems)) {
                String title = item.cleanTitle();
                if (title.isBlank()) continue;

                // 이미 다른 카테고리에서 사용한 기사 건너뜀
                String url = articleUrl(item);
                if (usedUrls.contains(url)) {
                    log.info("중복 기사 건너뜀. category={}, url={}", category, url);
                    // 기록은 아래 triedUrls 가드를 통과한 뒤에만 한다 — 키워드 목록이 겹쳐
                    // 같은 기사가 여러 검색 결과에 반복 등장하면, 가드보다 위에서 기록할 경우
                    // 한 기사가 CROSS_CATEGORY_USED 행을 여러 개 남겨 집계가 부풀려진다.
                    if (triedUrls.add(url)) {
                        attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                                AttemptStage.PREFILTER, AttemptReason.CROSS_CATEGORY_USED, null, null);
                    }
                    continue;
                }

                // 이번 사이클에 이 카테고리에서 이미 실패한 기사 — 조용히 건너뛴다.
                // 사유 로그는 첫 시도에서 이미 남았으므로 여기서 다시 찍으면 SKIP 사유 집계가
                // 부풀어(같은 기사가 여러 번 계수) 검수의 손실 분해를 왜곡한다.
                if (!triedUrls.add(url)) continue;

                if (isEditorialTitle(title)) {
                    log.info("사설·칼럼 기사 건너뜀. category={}, title={}", category, title);
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.PREFILTER, AttemptReason.EDITORIAL, null, null);
                    continue;
                }

                // 언론사 원래 페이지에서 본문을 가져온다 (robots.txt·AI 거부를 지킴) → 못 쓰면
                // description(~150자 스니펫)으로 생성. 어느 쪽을 왜 썼는지는 이 아래 모든 계측 행에
                // 실린다 — 스크래퍼 로그는 링버퍼 패턴에 안 걸려 이 비율을 볼 데가 없었다(2026-09-17).
                PublisherArticleScraper.ArticleFetch fetched = articleScraper.fetch(url);
                ContentSource contentSource = fetched.source();
                String content = fetched.hasBody() ? fetched.body() : item.cleanDescription();

                if (content.isBlank()) {
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.PREFILTER, AttemptReason.EMPTY_CONTENT, null, null,
                            contentSource);
                    continue;
                }

                GenerationOutcome outcome =
                        openAIQuizClient.generateQuiz(title, content, category, promptHistory);
                if (!outcome.isSuccess()) {
                    log.info("기사 건너뜀. category={}, title={}, stage={}, reason={}",
                            category, title, outcome.stage(), outcome.reason());
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            outcome.stage(), outcome.reason(), outcome.detail(), null,
                            contentSource);
                    continue;
                }

                GeneratedQuizDto dto = outcome.quiz();
                if (!isValidQuiz(dto)) {
                    log.warn("OpenAI 응답 유효성 검증 실패. title={}", title);
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.VALIDATE, AttemptReason.INVALID_RESPONSE, null, null,
                            contentSource);
                    continue;
                }

                String term = extractKeywordTerm(dto.getKeyword());

                // 저장 전 방어선 0: keyword 용어가 그 문항의 카테고리 표시명과 같으면 폐기.
                // 이때 keyword 의 정보량이 0이라(환율 문항의 용어가 "환율") 오답노트 목록이
                // `환율 / 환율 · 7-31` 처럼 같은 낱말을 두 줄에 겹쳐 찍는다. 프롬프트는 이미
                // 정보량 있는 용어를 요구하고 있으나 발행분 316건 중 12건이 이렇게 나왔고
                // 그중 7건이 최근 3주였다(2026-08-05 전수 측정) — 지시로는 안 막힌다.
                // 글자까지 같으면 정보량 0인 게 정의상 참이라 오탐이 원리적으로 없다.
                //
                // 아래 재사용 가드의 TERM_GUARD_EXEMPT 와 헷갈리지 말 것: 그쪽은 "같은 용어가
                // 며칠 만에 또 나오는가"를 보고 본원 용어를 봐주는 규칙이고, 여기는 "이 문항의
                // 카테고리와 같은 낱말인가"를 본다. 다른 카테고리 문항의 용어로 쓰이는 것은
                // 정보량이 있으므로(금리 문항의 용어 "환율") 막지 않는다.
                if (term != null && term.equals(category.getDisplayName())) {
                    log.info("keyword 용어가 카테고리명과 동일해 폐기. category={}, term={}, question={}",
                            category, term, dto.getQuestion());
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.VALIDATE, AttemptReason.TERM_EQUALS_CATEGORY,
                            "term=" + term, null, contentSource);
                    continue;
                }

                // 저장 전 방어선 1: 최근 동일 소재(keyword 용어) 재출제 차단.
                // 질문 나열 주입·렉시컬 검사는 문장 단위라 "문장이 다른 같은 소재"
                // (총량 규제 3연속 사례)를 못 막는다 — 용어 축으로 결정적으로 자른다.
                if (term != null && !TERM_GUARD_EXEMPT.contains(term)
                        && history.isRecentTerm(category, term)) {
                    log.info("최근 {}일 내 동일 keyword 용어 재출제로 폐기. category={}, term={}, question={}",
                            TERM_GUARD_DAYS, category, term, dto.getQuestion());
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.VALIDATE, AttemptReason.TERM_REUSE_GUARD,
                            "term=" + term, null, contentSource);
                    continue;
                }

                // 저장 전 방어선 2: 최근 이력과의 렉시컬 유사도 검사.
                // 프롬프트의 "중복 금지" 지시를 모델이 무시해도 여기서 걸러진다.
                Optional<QuizSimilarityChecker.Match> similar =
                        similarityChecker.findMostSimilar(dto.getQuestion(), history.lexicalPool());
                if (similar.isPresent()) {
                    QuizSimilarityChecker.Match match = similar.get();
                    log.info("최근 출제 이력과 유사하여 폐기. category={}, jaccard={}, dice={}, "
                                    + "candidate={}, existing={}",
                            category,
                            "%.2f".formatted(match.tokenJaccard()),
                            "%.2f".formatted(match.bigramDice()),
                            dto.getQuestion(), match.existingQuestion());
                    attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                            AttemptStage.VALIDATE, AttemptReason.LEXICAL_DUPLICATE,
                            "jaccard=%.2f dice=%.2f".formatted(
                                    match.tokenJaccard(), match.bigramDice()), null,
                            contentSource);
                    continue;
                }

                // NewsArticle 저장 (URL 중복 시 기존 레코드 재사용)
                NewsArticle article = newsArticleRepository.findByUrl(url)
                        .orElseGet(() -> newsArticleRepository.save(
                                NewsArticle.builder()
                                        .title(title)
                                        .url(url)
                                        .source("네이버뉴스")
                                        .publishedAt(parsePubDate(item.pubDate()))
                                        .category(category)
                                        .build()
                        ));

                // Choice 리스트 생성: 생성 AI의 정답 위치 편향을 저장 전에 보정한다.
                List<Choice> choices = buildChoicesForDisplay(
                        dto,
                        new Random(choiceShuffleSeed(dto))
                );

                // Quiz 저장. category 는 기사(article.category)가 아니라 '출제 슬롯'의
                // 카테고리를 저장한다 — 기사 재사용 시 라벨이 오염되는 문제를 원천 차단.
                Quiz saved = quizRepository.save(
                        Quiz.builder()
                                .article(article)
                                .category(category)
                                .quizDate(today)
                                .question(dto.getQuestion())
                                .explanation(dto.getExplanation())
                                .keyword(dto.getKeyword())
                                .choices(choices)
                                .build()
                );

                attemptRecorder.record(category.name(), runWindow, keyword, title, url,
                        AttemptStage.PUBLISHED, null, null, saved.getId(), contentSource);

                // 사용된 URL 등록 (다른 카테고리에서 재사용 방지)
                usedUrls.add(url);

                // 생성된 문항을 이력에 등록 — 이번 사이클의 다음 카테고리부터
                // 프롬프트 주입·렉시컬 검사·용어 가드 모두에 반영된다.
                history.register(dto.getQuestion(),
                        promptHistoryLine(term, dto.getQuestion()), category, term);

                log.info("퀴즈 생성 성공. category={}, keyword={}, title={}", category, keyword, title);
                return true;
            }

            log.info("키워드 후보 소진, 다음 키워드 시도. category={}, keyword={}", category, keyword);
        }

        log.warn("모든 키워드에서 퀴즈 생성 실패. category={}, 시도한 기사={}건(중복 제외)",
                category, triedUrls.size());
        return false;
    }

    /**
     * 퀴즈 생성 dry-run — 실제 파이프라인 전체(뉴스 검색 → 생성 → 룰베이스 →
     * Claude 검증 → 렉시컬 중복 검사)를 통과시키되 실데이터에는 아무것도 남기지 않는다.
     *
     * 용도: 프롬프트·검증 로직 변경 후 다음 날 06시를 기다리지 않고 즉시 품질 확인.
     * 이력에 등록하지 않으므로(no register) 반복 호출해도 실제 생성에 영향 없다.
     *
     * 룰 실험 워크벤치: extraGenRules/extraVerifyRules 로 룰 초안을 배포 없이 주입해
     * 효과를 확인할 수 있다. 결과는 실데이터와 분리된 trial_quiz 테이블에 자동 축적되어
     * 룰 버전 간 품질 비교(before/after)에 쓰인다.
     *
     * 주의: 후보 리젝 사유는 응답에 없고 서버 로그로 확인한다
     * (OpenAIQuizClient/QuizRuleValidator 가 이미 사유를 로깅함).
     */
    /**
     * 저장된 퀴즈 1건을 검증기에 재투입한다 — 검증 기준 실험의 회귀 테스트.
     *
     * 생성 A/B 는 결함 후보의 출현을 기다려야 해서 판정 불가로 끝나기 쉬우므로
     * (실험 #9 선례), 알려진 결함 사례를 강화 전/후 기준으로 각각 돌려
     * 적중률과 오탐을 직접 잰다. DB 는 읽기만 하고 아무것도 바꾸지 않는다.
     *
     * @param extraVerifyRules 실험용 추가 검증 기준 (null 이면 현행 프로덕션 기준)
     * @return valid=true 면 검증 통과(= 결함을 못 잡음)
     */
    @Transactional(readOnly = true)
    public boolean verifyStoredQuiz(Long quizId, String extraVerifyRules, String verifyModel) {
        Quiz quiz = quizRepository.findById(quizId)
                .orElseThrow(() -> new com.example.pinq_backend.quiz.exception.QuizNotFoundException(quizId));

        // GeneratedQuizDto 는 Jackson 역직렬화 전용(세터 없음)이라 맵으로 변환한다 —
        // 실험 편의를 위해 프로덕션 DTO 에 세터를 여는 것보다 안전하다.
        Map<String, Object> payload = Map.of(
                "skip", false,
                "question", nullSafe(quiz.getQuestion()),
                "explanation", nullSafe(quiz.getExplanation()),
                "keyword", nullSafe(quiz.getKeyword()),
                "choices", quiz.getChoices().stream()
                        .map(c -> Map.of(
                                "orderNum", c.getOrderNum(),
                                "content", nullSafe(c.getContent()),
                                "isAnswer", c.isAnswer()))
                        .toList());
        GeneratedQuizDto dto = trialObjectMapper.convertValue(payload, GeneratedQuizDto.class);

        boolean valid = openAIQuizClient.verifyStoredQuiz(
                dto, quiz.getCategory(), extraVerifyRules, verifyModel);
        log.info("[회귀검증] quizId={}, 실험기준={}, valid={}",
                quizId, extraVerifyRules == null ? "현행" : "강화", valid);
        return valid;
    }

    @Transactional
    public com.example.pinq_backend.quiz.dto.TrialQuizResponse trialGenerate(
            Category category, String extraGenRules, String extraVerifyRules, String model,
            String genPromptOverride, String verifyModel) {
        LocalDate today = LocalDate.now(clock);
        DedupHistory history = loadDedupHistory(today);
        List<String> promptHistory = history.promptQuestionsFor(category);
        List<String> keywords = CATEGORY_KEYWORDS.getOrDefault(
                category, List.of(category.getDisplayName()));

        int tried = 0;
        for (String keyword : keywords) {
            for (NaverNewsItem item : fullTextFirst(naverNewsClient.search(keyword, NEWS_FETCH_COUNT))) {
                String title = item.cleanTitle();
                if (title.isBlank()) continue;
                if (isEditorialTitle(title)) {
                    log.info("[dry-run] 사설·칼럼 기사 건너뜀. title={}", title);
                    continue;
                }

                PublisherArticleScraper.ArticleFetch fetched = articleScraper.fetch(articleUrl(item));
                String content = fetched.hasBody() ? fetched.body() : item.cleanDescription();
                if (content.isBlank()) continue;

                tried++;
                GenerationOutcome outcome = openAIQuizClient.generateQuiz(
                        title, content, category, promptHistory, extraGenRules, extraVerifyRules,
                        model, genPromptOverride, verifyModel);
                if (!outcome.isSuccess()) continue;

                GeneratedQuizDto dto = outcome.quiz();
                if (!isValidQuiz(dto)) continue;

                Optional<QuizSimilarityChecker.Match> similar =
                        similarityChecker.findMostSimilar(dto.getQuestion(), history.lexicalPool());
                if (similar.isPresent()) {
                    log.info("[dry-run] 이력 유사로 폐기. candidate={}, existing={}",
                            dto.getQuestion(), similar.get().existingQuestion());
                    continue;
                }

                String url = articleUrl(item);
                saveTrial(category, true, tried, dto, title, url,
                        genRulesForLog(extraGenRules, genPromptOverride), extraVerifyRules, model);
                return com.example.pinq_backend.quiz.dto.TrialQuizResponse
                        .success(category.name(), tried, dto, title, url);
            }
        }
        saveTrial(category, false, tried, null, null, null,
                genRulesForLog(extraGenRules, genPromptOverride), extraVerifyRules, model);
        return com.example.pinq_backend.quiz.dto.TrialQuizResponse.failure(category.name(), tried);
    }

    /**
     * 같은 기사를 원문과 네이버 요약으로 각각 생성해 어느 단계까지 가는지 비교한다 (DB 무변경).
     * 원문은 운영과 같은 스크래퍼로 서버에서 가져온다 — {@code link} 에는 언론사 원래 기사 URL
     * (originallink)을 준다. robots.txt·AI 거부로 받지 못하면 원문 쪽은 비운다.
     * 이력은 오늘 기준으로 두 입력에 같게 넣는다.
     */
    @Transactional(readOnly = true)
    public com.example.pinq_backend.quiz.dto.SourceComparisonResponse compareContentSources(
            Category category, String title, String link, String description) {
        DedupHistory history = loadDedupHistory(LocalDate.now(clock));
        List<String> promptHistory = history.promptQuestionsFor(category);

        String scraped = articleScraper.fetch(link).body();
        String desc = new NaverNewsItem(null, null, link, description, null).cleanDescription();

        var scrapedArm = scraped == null ? null
                : runComparisonArm(title, scraped, category, promptHistory, history);
        var descArm = desc.isBlank() ? null
                : runComparisonArm(title, desc, category, promptHistory, history);
        return new com.example.pinq_backend.quiz.dto.SourceComparisonResponse(
                category.name(), title, scraped == null ? 0 : scraped.length(), desc.length(),
                scrapedArm, descArm);
    }

    /** 기사를 가리키는 URL — 언론사 원래 주소가 있으면 그것, 없으면 네이버 link. 저장·수집 모두 이 값을 쓴다. */
    private static String articleUrl(NaverNewsItem item) {
        return item.originallink() != null && !item.originallink().isBlank()
                ? item.originallink() : item.link();
    }

    /**
     * 원문을 가져올 수 있는 후보(robots 허용, AI 거부 없음)를 앞으로 보낸다. 나머지 순서는 그대로다.
     *
     * 종전에는 검색 결과 순서대로 처리해, 원문 후보가 뒤에 있으면 그 앞의 요약 후보에 생성 호출을
     * 먼저 썼다. 같은 기사 100건 대조 실험에서 원문은 요약보다 발행 가능 문제가 3배였다(12 대 4,
     * docs/data/content-source-experiment-2026-12-08.md). 판정은 호스트별 robots.txt 캐시만 보며
     * 기사 페이지는 받지 않는다. 받은 뒤 본문 추출에 실패하거나 AI 금지 고지가 있으면 그 후보는
     * description 으로 생성되므로, 앞으로 보낸 후보가 모두 원문으로 생성된다는 보장은 없다.
     */
    private List<NaverNewsItem> fullTextFirst(List<NaverNewsItem> items) {
        List<NaverNewsItem> allowed = new ArrayList<>();
        List<NaverNewsItem> rest = new ArrayList<>();
        for (NaverNewsItem item : items) {
            (articleScraper.isFetchAllowed(articleUrl(item)) ? allowed : rest).add(item);
        }
        allowed.addAll(rest);
        return allowed;
    }

    private com.example.pinq_backend.quiz.dto.SourceComparisonResponse.Arm runComparisonArm(
            String title, String content, Category category, List<String> promptHistory,
            DedupHistory history) {
        GenerationOutcome outcome = openAIQuizClient.generateQuiz(title, content, category, promptHistory);
        if (!outcome.isSuccess()) {
            return new com.example.pinq_backend.quiz.dto.SourceComparisonResponse.Arm(
                    outcome.stage().name(), outcome.reason() == null ? null : outcome.reason().name(),
                    outcome.detail(), null);
        }
        GeneratedQuizDto dto = outcome.quiz();
        if (!isValidQuiz(dto)) {
            return new com.example.pinq_backend.quiz.dto.SourceComparisonResponse.Arm(
                    "VALIDATE", "INVALID_SHAPE", null, dto.getQuestion());
        }
        Optional<QuizSimilarityChecker.Match> similar =
                similarityChecker.findMostSimilar(dto.getQuestion(), history.lexicalPool());
        if (similar.isPresent()) {
            return new com.example.pinq_backend.quiz.dto.SourceComparisonResponse.Arm(
                    "SIMILARITY", "SIMILAR_TO_HISTORY", similar.get().existingQuestion(), dto.getQuestion());
        }
        return new com.example.pinq_backend.quiz.dto.SourceComparisonResponse.Arm(
                "PUBLISHED", null, null, dto.getQuestion());
    }

    /**
     * 사설·칼럼·기고류 판정 — 제목 코너명 기반 룰베이스 차단.
     *
     * 프롬프트 SKIP 기준("사설·칼럼 등 주관적 분석")이 있지만 LLM이 간헐적으로 놓침
     * (2026-07-12 실사고: "[기자의 눈]" 칼럼이 INFLATION 퀴즈로 발행됨).
     * 한국 언론의 오피니언 코너명은 제목에 정형화되어 있어 0원 룰베이스로 선차단한다.
     */
    private static final java.util.regex.Pattern EDITORIAL_TITLE = java.util.regex.Pattern.compile(
            "\\[\\s*(사설|칼럼|기고|오피니언|시론|논단|데스크|기자수첩|취재수첩|여적|만물상"
                    + "|기자의\\s*눈|데스크의\\s*눈|현장에서|편집국에서|특파원\\s*칼럼|[가-힣]{2,7}\\s*칼럼"
                    // 언론사명+에세이 코너 (실사고 2026-07-13: "[한경에세이]" 통과)
                    + "|[가-힣]{0,7}에세이"
                    + "|[가-힣]{2,4}의\\s*(눈|창|시각|시선|수첩|칼럼|썰))\\s*\\]"
                    + "|^\\s*(사설|시론|기고)\\s*[:：\\-]");

    private static boolean isEditorialTitle(String title) {
        return EDITORIAL_TITLE.matcher(title).find();
    }

    /** 프롬프트 전면 교체 실험은 extra_gen_rules 컬럼에 마커와 함께 기록해 룰 주입 실험과 구분한다. */
    private static String genRulesForLog(String extraGenRules, String genPromptOverride) {
        if (genPromptOverride != null && !genPromptOverride.isBlank()) {
            return "[PROMPT_OVERRIDE]\n" + genPromptOverride;
        }
        return extraGenRules;
    }

    /** dry-run 결과를 실험 로그 테이블에 축적한다. 저장 실패가 dry-run 응답을 막지 않게 방어. */
    private void saveTrial(
            Category category, boolean success, int tried, GeneratedQuizDto dto,
            String articleTitle, String articleUrl, String extraGenRules, String extraVerifyRules,
            String model) {
        try {
            String choicesJson = dto == null ? null
                    : trialObjectMapper.writeValueAsString(dto.getChoices());
            trialQuizRepository.save(com.example.pinq_backend.quiz.domain.TrialQuiz.record(
                    category.name(), success, tried,
                    dto == null ? null : dto.getQuestion(),
                    choicesJson,
                    dto == null ? null : dto.getExplanation(),
                    dto == null ? null : dto.getKeyword(),
                    articleTitle, articleUrl, extraGenRules, extraVerifyRules, model));
        } catch (Exception e) {
            log.warn("[dry-run] 실험 로그 저장 실패 (응답에는 영향 없음)", e);
        }
    }

    /** axis 가드 시뮬레이션 창 (일). 2단계 AXIS_GUARD_DAYS 기본 후보와 같은 값. */
    private static final int AXIS_DRY_RUN_WINDOW_DAYS = 7;

    /**
     * 명명 수렴성 dry-run (스펙 2026-08-08-axis-dedup-design.md 1단계) — DB 무변경, 이력 미등록.
     *
     * 과거 발행분을 quiz_date 오름차순으로 라벨링하되, 이미 부여한 라벨을
     * 다음 호출의 재사용 목록으로 넘긴다 — 프로덕션의 증분 생성 흐름을 모사해야
     * 수렴성 측정이 실제와 같은 조건이 된다 (한 번에 전부 보여주면 과대평가).
     *
     * 알려진 한계: 카테고리는 loadDedupHistory 와 같은 article 경유 프록시라
     * 기사 재사용 시 실제 출제 카테고리와 어긋날 수 있다.
     */
    @Transactional(readOnly = true)
    public AxisLabelResponse labelAxes(Category category, int days) {
        LocalDate today = LocalDate.now(clock);
        List<Quiz> quizzes = quizRepository.findAllByQuizDateGreaterThanEqual(today.minusDays(days))
                .stream()
                .filter(q -> q.getCategory() == category)
                .sorted(Comparator.comparing(Quiz::getQuizDate))
                .toList();

        List<AxisLabelResponse.Item> items = new ArrayList<>();
        List<String> knownAxes = new ArrayList<>();        // 부여 순서 유지 (재사용 목록)
        Map<String, LocalDate> lastSeen = new HashMap<>(); // axis → 마지막 등장일 (차단 판정)
        int failed = 0;

        for (Quiz quiz : quizzes) {
            Optional<String> axisOpt = openAIQuizClient.labelAxis(
                    quiz.getQuestion(), quiz.getKeyword(), category, knownAxes);
            if (axisOpt.isEmpty()) {
                failed++;
                continue;
            }
            String axis = axisOpt.get();

            LocalDate prev = lastSeen.get(axis);
            boolean wouldBlock = prev != null
                    && !prev.isBefore(quiz.getQuizDate().minusDays(AXIS_DRY_RUN_WINDOW_DAYS));

            items.add(new AxisLabelResponse.Item(
                    quiz.getId(), quiz.getQuizDate(),
                    extractKeywordTerm(quiz.getKeyword()), axis, wouldBlock));
            if (!knownAxes.contains(axis)) knownAxes.add(axis);
            lastSeen.put(axis, quiz.getQuizDate());
        }

        int blocked = (int) items.stream().filter(AxisLabelResponse.Item::wouldBlock).count();
        return new AxisLabelResponse(category.name(), days, items.size(), failed, blocked, items);
    }

    /**
     * 이번 생성 사이클에서 쓰는 중복 방지 이력.
     *
     * @param promptQuestionsByCategory 카테고리별 최근 {@link #PROMPT_HISTORY_DAYS}일 문항.
     *                                  생성·검증 프롬프트에 "중복 금지" 목록으로 주입된다.
     * @param lexicalPool               최근 {@link #DEDUP_HISTORY_DAYS}일 전체 카테고리 문항.
     *                                  저장 전 렉시컬 유사도 검사 대상.
     * @param generatedToday            이번 사이클에서 새로 생성된 문항.
     *                                  프롬프트·렉시컬 검사 양쪽에 즉시 반영되어
     *                                  같은 날 카테고리 간 개념 중복을 막는다.
     */
    private record DedupHistory(
            Map<Category, List<String>> promptQuestionsByCategory,
            List<String> lexicalPool,
            List<String> generatedToday,
            Map<Category, Set<String>> recentTermsByCategory
    ) {
        /** 해당 카테고리의 프롬프트 주입용 문항 목록 (최근 이력 + 오늘 생성분). */
        List<String> promptQuestionsFor(Category category) {
            List<String> merged = new ArrayList<>(
                    promptQuestionsByCategory.getOrDefault(category, List.of()));
            merged.addAll(generatedToday);
            return merged;
        }

        /**
         * 새로 생성된 문항을 이력에 등록.
         * 렉시컬 풀에는 원문 질문(유사도 계산 오염 방지), 프롬프트에는 [용어] 라인,
         * 용어 가드에는 keyword 용어를 넣는다.
         */
        void register(String question, String promptLine, Category category, String term) {
            lexicalPool.add(question);
            generatedToday.add(promptLine);
            if (term != null) {
                recentTermsByCategory.computeIfAbsent(category, c -> new HashSet<>()).add(term);
            }
        }

        /** 같은 카테고리에서 최근 TERM_GUARD_DAYS 내(오늘 생성분 포함) 등장한 용어인가. */
        boolean isRecentTerm(Category category, String term) {
            return recentTermsByCategory.getOrDefault(category, Set.of()).contains(term);
        }
    }

    /**
     * DB에서 최근 퀴즈를 읽어 중복 방지 이력을 구성한다.
     * 렉시컬 검사용 풀(60일·전체 카테고리)과 프롬프트 주입용(30일·카테고리별)을 한 쿼리로 만든다.
     *
     * 알려진 한계: 카테고리 분류는 article.category 를 프록시로 쓰는데, 저장 시
     * findByUrl 로 기존 기사를 재사용하면 기사의 '최초' 카테고리가 따라와 실제 출제
     * 카테고리와 어긋날 수 있다 (그 문항은 잘못된 카테고리의 프롬프트 이력에 들어감).
     * 렉시컬 풀은 카테고리 무관이라 영향이 없고, 근본 해결은 Quiz 에 category 컬럼을
     * 추가하는 것이다 (별도 마이그레이션 예정).
     */
    private DedupHistory loadDedupHistory(LocalDate today) {
        List<Quiz> recentQuizzes = quizRepository.findAllByQuizDateGreaterThanEqual(
                today.minusDays(DEDUP_HISTORY_DAYS));
        LocalDate promptFrom = today.minusDays(PROMPT_HISTORY_DAYS);

        Map<Category, List<String>> byCategory = new EnumMap<>(Category.class);
        List<String> lexicalPool = new ArrayList<>();
        Map<Category, Set<String>> recentTerms = new EnumMap<>(Category.class);
        LocalDate termFrom = today.minusDays(TERM_GUARD_DAYS);
        for (Quiz quiz : recentQuizzes) {
            lexicalPool.add(quiz.getQuestion());
            String term = extractKeywordTerm(quiz.getKeyword());
            if (!quiz.getQuizDate().isBefore(promptFrom)) {
                // 프롬프트 이력에 소재 축([용어])을 명시 — 질문 문장만 나열하면 모델이
                // "문장이 다른 같은 소재"를 못 알아본다 (총량 규제 3연속 실측).
                byCategory.computeIfAbsent(quiz.getCategory(), c -> new ArrayList<>())
                        .add(promptHistoryLine(term, quiz.getQuestion()));
            }
            if (term != null && !quiz.getQuizDate().isBefore(termFrom)) {
                recentTerms.computeIfAbsent(quiz.getCategory(), c -> new HashSet<>()).add(term);
            }
        }
        log.info("중복 방지 이력 로드. 렉시컬 풀={}건, 프롬프트 주입 대상={}건, 용어 가드={}건",
                lexicalPool.size(),
                byCategory.values().stream().mapToInt(List::size).sum(),
                recentTerms.values().stream().mapToInt(Set::size).sum());
        return new DedupHistory(byCategory, lexicalPool, new ArrayList<>(), recentTerms);
    }

    /** Map.of 는 null 을 허용하지 않으므로 빈 문자열로 치환한다. */
    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    /** keyword("용어: 정의")에서 소재 용어(콜론 앞)를 뽑는다. 콜론이 없으면 null. */
    static String extractKeywordTerm(String keyword) {
        if (keyword == null || keyword.isBlank()) return null;
        for (int i = 0; i < keyword.length(); i++) {
            char ch = keyword.charAt(i);
            if (ch == ':' || ch == '：') {
                String term = keyword.substring(0, i).trim();
                return term.isEmpty() ? null : term;
            }
        }
        return null;
    }

    /** 프롬프트 이력 한 줄 — 소재 축을 [용어]로 앞에 붙인다. 용어가 없으면 질문만. */
    private static String promptHistoryLine(String term, String question) {
        return term != null ? "[" + term + "] " + question : question;
    }

    /** OpenAI 응답이 퀴즈 도메인 규칙을 충족하는지 검증. */
    private boolean isValidQuiz(GeneratedQuizDto dto) {
        if (dto.getQuestion() == null || dto.getQuestion().isBlank()) return false;
        if (dto.getChoices() == null || dto.getChoices().size() != 4) return false;
        if (dto.getExplanation() == null || dto.getExplanation().isBlank()) return false;

        long answerCount = dto.getChoices().stream()
                .filter(GeneratedQuizDto.ChoiceDto::isAnswer)
                .count();
        return answerCount == 1;
    }

    static List<Choice> buildChoicesForDisplay(GeneratedQuizDto dto, Random random) {
        List<GeneratedQuizDto.ChoiceDto> shuffled = new ArrayList<>(dto.getChoices());
        Collections.shuffle(shuffled, random);

        List<Choice> choices = new ArrayList<>(shuffled.size());
        for (int i = 0; i < shuffled.size(); i++) {
            GeneratedQuizDto.ChoiceDto c = shuffled.get(i);
            choices.add(Choice.builder()
                    .orderNum(i + 1)
                    .content(c.getContent())
                    .answer(c.isAnswer())
                    .build());
        }
        return choices;
    }

    static long choiceShuffleSeed(GeneratedQuizDto dto) {
        return Objects.hash(
                dto.getQuestion(),
                dto.getExplanation(),
                dto.getKeyword(),
                dto.getChoices().stream()
                        .map(GeneratedQuizDto.ChoiceDto::getContent)
                        .toList()
        );
    }

    /**
     * 네이버 pubDate 파싱.
     * 형식: "Mon, 14 May 2026 10:00:00 +0900"
     * 파싱 실패 시 현재 시각 반환.
     */
    private java.time.LocalDateTime parsePubDate(String pubDate) {
        if (pubDate == null || pubDate.isBlank()) {
            return java.time.LocalDateTime.now(clock);
        }
        try {
            return ZonedDateTime.parse(pubDate, PUB_DATE_FORMATTER).toLocalDateTime();
        } catch (Exception e) {
            log.warn("pubDate 파싱 실패: {}", pubDate);
            return java.time.LocalDateTime.now(clock);
        }
    }
}
