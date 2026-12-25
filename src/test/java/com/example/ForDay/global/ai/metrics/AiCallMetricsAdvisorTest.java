package com.example.ForDay.global.ai.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
@DisplayName("AiCallMetricsAdvisor - AI 호출 지연·토큰 측정")
class AiCallMetricsAdvisorTest {

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final AiCallMetricsAdvisor sut = new AiCallMetricsAdvisor(meterRegistry);
    private final ChatClientRequest request = new ChatClientRequest(new Prompt("안녕"), Map.of());

    @Mock
    private CallAdvisorChain chain;

    @AfterEach
    void clearHolder() {
        AiCallMetricsHolder.clear();
    }

    private ChatClientResponse responseWithUsage(Integer prompt, Integer completion, Integer total) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .model("gpt-4o-mini")
                .usage(new DefaultUsage(prompt, completion, total))
                .build();
        ChatResponse chatResponse = new ChatResponse(List.of(new Generation(new AssistantMessage("응답"))), metadata);
        return new ChatClientResponse(chatResponse, Map.of());
    }

    @Nested
    @DisplayName("호출이 성공하면")
    class WhenSuccess {

        @Test
        @DisplayName("응답은 그대로 돌려주고, 지연과 토큰 수를 Holder에 남긴다")
        void 응답을_그대로_돌려주고_지표를_남긴다() {
            ChatClientResponse expected = responseWithUsage(520, 87, 607);
            given(chain.nextCall(any())).willReturn(expected);

            ChatClientResponse actual = sut.adviseCall(request, chain);

            assertThat(actual).isSameAs(expected);
            AiCallMetrics metrics = AiCallMetricsHolder.consume();
            assertThat(metrics).isNotNull();
            assertThat(metrics.latencyMs()).isGreaterThanOrEqualTo(0L);
            assertThat(metrics.promptTokens()).isEqualTo(520);
            assertThat(metrics.completionTokens()).isEqualTo(87);
            assertThat(metrics.totalTokens()).isEqualTo(607);
        }

        @Test
        @DisplayName("Micrometer에 지연(성공)과 프롬프트·출력 토큰 지표를 남긴다")
        void 마이크로미터_지표를_남긴다() {
            given(chain.nextCall(any())).willReturn(responseWithUsage(520, 87, 607));

            sut.adviseCall(request, chain);

            assertThat(meterRegistry.get("ai.call.latency")
                    .tag("outcome", "success").tag("model", "gpt-4o-mini").timer().count()).isEqualTo(1);
            assertThat(meterRegistry.get("ai.call.tokens")
                    .tag("type", "completion").summary().totalAmount()).isEqualTo(87.0);
            assertThat(meterRegistry.get("ai.call.tokens")
                    .tag("type", "prompt").summary().totalAmount()).isEqualTo(520.0);
        }

        @Test
        @DisplayName("모델이 usage를 돌려주지 않으면 토큰 수는 null이고 지연만 남긴다")
        void usage가_없으면_지연만_남긴다() {
            ChatResponse noUsage = new ChatResponse(List.of(new Generation(new AssistantMessage("응답"))));
            given(chain.nextCall(any())).willReturn(new ChatClientResponse(noUsage, Map.of()));

            sut.adviseCall(request, chain);

            AiCallMetrics metrics = AiCallMetricsHolder.consume();
            assertThat(metrics).isNotNull();
            assertThat(metrics.latencyMs()).isGreaterThanOrEqualTo(0L);
            assertThat(metrics.completionTokens()).isNull();
        }
    }

    @Nested
    @DisplayName("호출이 실패하면")
    class WhenFailure {

        @Test
        @DisplayName("예외는 그대로 던지고, 지연은 남긴다(토큰 수는 없음)")
        void 예외를_던지고_지연은_남긴다() {
            given(chain.nextCall(any())).willThrow(new RuntimeException("타임아웃"));

            assertThatThrownBy(() -> sut.adviseCall(request, chain))
                    .isInstanceOf(RuntimeException.class).hasMessage("타임아웃");

            AiCallMetrics metrics = AiCallMetricsHolder.consume();
            assertThat(metrics).isNotNull();
            assertThat(metrics.latencyMs()).isGreaterThanOrEqualTo(0L);
            assertThat(metrics.promptTokens()).isNull();
            assertThat(meterRegistry.get("ai.call.latency").tag("outcome", "error").timer().count()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("이전 호출이 남긴 값이 있으면")
    class WhenStaleValue {

        @Test
        @DisplayName("새 호출이 시작할 때 비워서 다른 호출의 지표가 섞이지 않는다")
        void 이전_호출의_값은_지워진다() {
            AiCallMetricsHolder.set(new AiCallMetrics(999999L, 1, 1, 2));
            given(chain.nextCall(any())).willAnswer(invocation -> {
                // 체인 안(= 모델 호출 중)에서는 이전 값이 이미 비워져 있어야 한다.
                assertThat(AiCallMetricsHolder.consume()).isNull();
                return responseWithUsage(10, 5, 15);
            });

            sut.adviseCall(request, chain);

            assertThat(AiCallMetricsHolder.consume().latencyMs()).isLessThan(999999L);
        }
    }
}
