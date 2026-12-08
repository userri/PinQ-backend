package com.example.pinq_backend.quiz.dto;

/**
 * 같은 기사를 원문과 네이버 요약으로 각각 생성한 결과 (admin 전용, DB 무변경).
 *
 * 운영 집계에서 요약 후보의 호출당 발행률은 원문 후보보다 낮지만, 두 후보군은
 * 언론사 구성이 달라 텍스트 길이의 효과만 따로 볼 수 없다. 같은 기사를 두 입력으로
 * 돌려 그 차이만 잰다.
 *
 * @param scrapedLength 서버에서 긁은 원문 길이 (스크래핑 실패면 0, 그때 scraped 는 null)
 */
public record SourceComparisonResponse(
    String category,
    String title,
    int scrapedLength,
    int descriptionLength,
    Arm scraped,
    Arm description
) {
    /**
     * @param stage    끝난 단계 (발행 가능이면 PUBLISHED, 이력 유사 폐기는 SIMILARITY)
     * @param reason   실패 사유 (성공이면 null)
     * @param detail   사유 원문 (SKIP 사유·룰 반려 사유 등)
     * @param question 생성된 질문 (생성 단계를 넘긴 경우만)
     */
    public record Arm(String stage, String reason, String detail, String question) {}
}
