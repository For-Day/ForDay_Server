package com.example.ForDay.global.ai.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 외부 LLM을 호출하는 메서드, 또는 그 호출로 이어지는 메서드를 표시한다.
 *
 * <p>LLM 호출은 수 초가 걸리고 실패·지연의 꼬리가 길다. {@code @Transactional} 안에서 부르면 응답을
 * 기다리는 내내 DB 커넥션(Hikari 기본 10개)을 쥐고 있어, 풀 크기 ÷ LLM 지연이 곧 처리량 상한이 된다.
 * LLM이 2초만 느려져도 LLM과 무관한 API까지 커넥션을 못 얻는다(#429 1단계 측정, docs/perf/ai-call-transaction.md).
 *
 * <p>{@code ArchitectureTest}가 두 가지를 검사한다.
 * <ul>
 *   <li>S6: {@code @Transactional} 메서드는 이 표시가 붙은 메서드를 호출하지 않는다.</li>
 *   <li>S7: {@code ChatClient}를 직접 쓰는 메서드는 이 표시가 붙어 있다. 새 LLM 진입점이 표시 없이
 *       생기는 것을 막는다.</li>
 * </ul>
 *
 * <p><b>붙이는 곳:</b> {@code ChatClient}나 {@code AiInsightPort}를 직접 쓰는 메서드와, 그것을 감싸
 * 호출하는 도메인 메서드(예: {@code HobbyAiSummaryService#determine}). 감싼 메서드의 표시는 사람이
 * 지킨다 - 호출 사슬을 끝까지 추적하지 않는 것이 이 검사의 한계다.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface CallsLlm {
}
