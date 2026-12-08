package com.example.pinq_backend.config;

import com.example.pinq_backend.news.dto.GeneratedQuizDto;
import com.example.pinq_backend.news.dto.NaverNewsItem;
import com.example.pinq_backend.news.dto.NaverNewsResponse;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.context.annotation.Configuration;

/**
 * GraalVM 네이티브 이미지용 리플렉션 힌트. JVM 에서는 아무 일도 하지 않는다.
 *
 * Spring AOT 는 컨트롤러의 요청 · 응답 타입은 스스로 등록하지만, 앱 코드가 ObjectMapper 로 직접
 * 역직렬화하는 타입은 모른다. 등록이 없으면 네이티브에서
 * "Cannot construct instance of GeneratedQuizDto ... this appears to be a native image" 로 실패한다
 * (2026-12-08 스파이크: /api/admin/quizzes/{id}/verify 400, OpenAI 생성 응답 파싱도 같은 타입).
 *
 * - GeneratedQuizDto  : OpenAIQuizClient.parseQuiz(readValue), QuizGenerationService(convertValue · writeValueAsString)
 * - NaverNewsResponse · NaverNewsItem : NaverNewsClient(readValue)
 * 카카오 · 구글 응답 레코드는 private 이라 각 서비스 클래스에 붙였다.
 */
@Configuration(proxyBeanMethods = false)
@RegisterReflectionForBinding({GeneratedQuizDto.class, NaverNewsResponse.class, NaverNewsItem.class})
public class NativeHintsConfig {
}
