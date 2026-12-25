package com.example.ForDay.global.ai.metrics;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.core.Ordered;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 모든 ChatClient 호출의 지연과 토큰 사용량을 한곳에서 잰다.
 *
 * <ul>
 *   <li>{@link AiCallMetricsHolder}에 두어 {@code AiCallLogService}가 {@code ai_call_logs}에 함께 저장한다.
 *       호출 종류별로 "지연이 출력 토큰 수에 비례하는가"를 로그에서 분석할 수 있다.</li>
 *   <li>Micrometer로도 남겨 Prometheus에서 바로 p95를 본다(Mongo 없이):
 *       {@code ai_call_latency_seconds}, {@code ai_call_tokens}.</li>
 * </ul>
 *
 * <p>가장 안쪽(LOWEST_PRECEDENCE)에 둔다 - 다른 어드바이저의 처리 시간이 섞이지 않고 모델 호출 시간에
 * 가깝게 잰다. 실패해도 지연은 남긴다.
 */
public class AiCallMetricsAdvisor implements CallAdvisor {

    public static final String NAME = "aiCallMetricsAdvisor";

    private final MeterRegistry meterRegistry;

    public AiCallMetricsAdvisor(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        // 이전 호출이 남긴 값이 이번 호출의 로그에 붙지 않도록 시작할 때 비운다.
        AiCallMetricsHolder.clear();

        long start = System.nanoTime();
        ChatClientResponse response = null;
        boolean success = false;
        try {
            response = chain.nextCall(request);
            success = true;
            return response;
        } finally {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Usage usage = usageOf(response);

            AiCallMetrics metrics = new AiCallMetrics(
                    latencyMs,
                    usage == null ? null : usage.getPromptTokens(),
                    usage == null ? null : usage.getCompletionTokens(),
                    usage == null ? null : usage.getTotalTokens());
            AiCallMetricsHolder.set(metrics);
            publish(metrics, success, modelOf(response));
        }
    }

    private void publish(AiCallMetrics metrics, boolean success, String model) {
        // 지표 기록 실패가 AI 응답 흐름을 깨면 안 된다.
        try {
            Timer.builder("ai.call.latency")
                    .description("AI 모델 호출 지연")
                    .tag("outcome", success ? "success" : "error")
                    .tag("model", model)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(meterRegistry)
                    .record(Duration.ofMillis(metrics.latencyMs()));

            recordTokens("prompt", metrics.promptTokens(), model);
            recordTokens("completion", metrics.completionTokens(), model);
        } catch (Exception ignored) {
            // 의도적으로 삼킨다.
        }
    }

    private void recordTokens(String type, Integer tokens, String model) {
        if (tokens == null) {
            return;
        }
        DistributionSummary.builder("ai.call.tokens")
                .description("AI 호출 토큰 수")
                .tag("type", type)
                .tag("model", model)
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(meterRegistry)
                .record(tokens);
    }

    // usage가 없을 때 Spring AI는 null이 아니라 0으로 채운 빈 Usage를 돌려준다. 그대로 두면 로그에
    // "토큰 0개, 지연 N초"가 남아 지연-토큰 회귀 분석을 왜곡한다. 실제 호출은 프롬프트 토큰이 항상 0보다
    // 크므로, 전부 0이면 "정보 없음"(null)으로 취급한다.
    private static Usage usageOf(ChatClientResponse response) {
        ChatResponse chatResponse = response == null ? null : response.chatResponse();
        if (chatResponse == null || chatResponse.getMetadata() == null) {
            return null;
        }
        Usage usage = chatResponse.getMetadata().getUsage();
        if (usage == null || (zeroOrNull(usage.getPromptTokens())
                && zeroOrNull(usage.getCompletionTokens())
                && zeroOrNull(usage.getTotalTokens()))) {
            return null;
        }
        return usage;
    }

    private static boolean zeroOrNull(Integer value) {
        return value == null || value == 0;
    }

    private static String modelOf(ChatClientResponse response) {
        ChatResponse chatResponse = response == null ? null : response.chatResponse();
        if (chatResponse == null || chatResponse.getMetadata() == null) {
            return "unknown";
        }
        String model = chatResponse.getMetadata().getModel();
        return (model == null || model.isBlank()) ? "unknown" : model;
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
