package com.example.pinq_backend.quiz.controller;

import com.example.pinq_backend.article.domain.Category;
import com.example.pinq_backend.quiz.dto.AxisLabelResponse;
import com.example.pinq_backend.quiz.dto.TrialQuizResponse;
import com.example.pinq_backend.quiz.service.QuizGenerationService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 퀴즈 수동 생성 어드민 API.
 *
 * POST /api/admin/quizzes/generate
 *  → 즉시 오늘 퀴즈 4개를 생성(또는 재생성)한다. ⚠️ 오늘 세트를 삭제 후 재생성 (파괴적).
 *  → 스케줄러 실행 전 테스트 / 장애 복구 시 사용.
 *
 * POST /api/admin/quizzes/test-generate?category=INTEREST_RATE
 *  → dry-run: 실제 파이프라인 전체를 통과시키되 저장하지 않고 결과를 반환한다.
 *  → 프롬프트·검증 변경 후 06시를 기다리지 않고 품질을 즉시 검수하는 용도.
 *  → category 필수 (전체 4개를 한 번에 돌리면 nginx 타임아웃(60s)을 넘길 수 있어
 *     카테고리 단위로 호출한다).
 */
@RestController
@RequestMapping("/api/admin/quizzes")
@RequiredArgsConstructor
public class QuizGenerationController {

    private final QuizGenerationService quizGenerationService;

    @PostMapping("/generate")
    public ResponseEntity<Map<String, Object>> generate() {
        int count = quizGenerationService.generateTodayQuizzes();
        return ResponseEntity.ok(Map.of(
            "message", "퀴즈 생성 완료",
            "generatedCount", count
        ));
    }

    /**
     * @param extraGenRules    (선택) 생성 프롬프트에 임시 주입할 실험 규칙
     * @param extraVerifyRules (선택) Claude 검증에 임시 주입할 실험 기준
     * @param model             (선택) 생성 모델 오버라이드 — 모델 A/B 비교용 (예: gpt-4.1)
     * @param genPromptOverride (선택) 생성 시스템 프롬프트 전면 교체 — 프롬프트 간소화 A/B.
     *                          응답 JSON 형식 지시를 반드시 포함할 것 (없으면 파싱 실패로 전량 폐기)
     * @param verifyModel       (선택) 검증 모델 오버라이드 — 검증 A/B 비교용 (예: claude-opus-4-8)
     */
    public record TrialGenerateRequest(
            String extraGenRules, String extraVerifyRules, String model, String genPromptOverride,
            String verifyModel) {}

    @PostMapping("/test-generate")
    public ResponseEntity<TrialQuizResponse> testGenerate(
        @RequestParam("category") Category category,
        @org.springframework.web.bind.annotation.RequestBody(required = false) TrialGenerateRequest request
    ) {
        String gen = request != null ? request.extraGenRules() : null;
        String verify = request != null ? request.extraVerifyRules() : null;
        String model = request != null ? request.model() : null;
        String promptOverride = request != null ? request.genPromptOverride() : null;
        String verifyModel = request != null ? request.verifyModel() : null;
        return ResponseEntity.ok(
                quizGenerationService.trialGenerate(category, gen, verify, model, promptOverride, verifyModel));
    }

    /**
     * axis 명명 수렴성 dry-run (스펙 2026-08-08-axis-dedup-design.md 1단계).
     * DB 무변경 — 라벨은 응답으로만 반환한다. 카테고리당 최근 N일 발행분을
     * 날짜순 증분 라벨링하고 "가드를 켰다면 막혔을 건수"를 함께 센다.
     *
     * ⚠️ 카테고리당 문항 수만큼 순차 OpenAI 호출 → 수십 초 소요.
     *    nginx(60s)를 피해 컨테이너 안에서 localhost:8080 으로 호출할 것 (회귀 하네스와 동일).
     */
    @PostMapping("/label-axes")
    public ResponseEntity<AxisLabelResponse> labelAxes(
        @RequestParam("category") Category category,
        @RequestParam(value = "days", defaultValue = "30") int days
    ) {
        return ResponseEntity.ok(quizGenerationService.labelAxes(category, days));
    }

    public record SourceComparisonRequest(String title, String link, String description) {}

    /**
     * 같은 기사를 원문(서버에서 스크래핑)과 네이버 요약으로 각각 생성해 비교한다. DB 무변경.
     * 생성 2회 + 검증 최대 2회라 수십 초 걸릴 수 있다 — 컨테이너 안에서 localhost:8080 으로 호출할 것.
     */
    @PostMapping("/compare-sources")
    public ResponseEntity<com.example.pinq_backend.quiz.dto.SourceComparisonResponse> compareSources(
        @RequestParam("category") Category category,
        @org.springframework.web.bind.annotation.RequestBody SourceComparisonRequest request
    ) {
        return ResponseEntity.ok(quizGenerationService.compareContentSources(
                category, request.title(), request.link(), request.description()));
    }

    /** @param extraVerifyRules (선택) 실험용 추가 검증 기준. 없으면 현행 프로덕션 기준으로 판정 */
    public record VerifyStoredRequest(String extraVerifyRules, String verifyModel) {}

    /**
     * 저장된 퀴즈를 검증기에 재투입한다 — 검증 기준 실험의 회귀 테스트용 (DB 변경 없음).
     * 알려진 결함 사례를 강화 전/후 기준으로 각각 돌려 적중·오탐을 직접 측정한다.
     */
    @PostMapping("/{quizId}/verify")
    public ResponseEntity<Map<String, Object>> verifyStored(
        @org.springframework.web.bind.annotation.PathVariable Long quizId,
        @org.springframework.web.bind.annotation.RequestBody(required = false) VerifyStoredRequest request
    ) {
        String rules = request != null ? request.extraVerifyRules() : null;
        String verifyModel = request != null ? request.verifyModel() : null;
        boolean valid = quizGenerationService.verifyStoredQuiz(quizId, rules, verifyModel);
        return ResponseEntity.ok(Map.of(
            "quizId", quizId,
            "criteria", rules == null || rules.isBlank() ? "현행" : "강화",
            "valid", valid
        ));
    }
}
