package com.example.ForDay.global.ai.metrics;

/**
 * AI 호출 1건의 지연과 토큰 사용량.
 *
 * <p>토큰 수는 모델이 usage를 돌려주지 않았거나 호출이 실패하면 null이다. 지연은 호출이 실패해도
 * 남는다 - 타임아웃·재시도로 얼마나 기다렸는지가 실패 호출에서 가장 궁금한 값이다.
 *
 * @param latencyMs        모델 호출에 걸린 시간(밀리초)
 * @param promptTokens     입력 토큰 수
 * @param completionTokens 출력 토큰 수
 * @param totalTokens      전체 토큰 수
 */
public record AiCallMetrics(long latencyMs, Integer promptTokens, Integer completionTokens, Integer totalTokens) {
}
