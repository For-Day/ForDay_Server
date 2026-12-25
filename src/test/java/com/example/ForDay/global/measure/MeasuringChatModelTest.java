package com.example.ForDay.global.measure;

import com.example.ForDay.global.measure.adapter.MeasuringChatModel;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #429 측정 하네스의 가장 큰 가정을 검증한다: {@code measure} 프로파일의 가짜 {@code ChatModel}이
 * Spring AI 자동 구성이 만드는 {@code OpenAiChatModel}을 제치고 {@code ChatClient}에 물리는가.
 *
 * <p>호출부 세 곳이 전부 {@code ChatClient}를 쓰므로, 이 연결이 틀리면 부하 구간에 실제 OpenAI가
 * 호출된다(비용·키 노출·지연 통제 불가). 앱 전체를 띄우지 않고 같은 자동 구성만 모아 확인한다 -
 * 외부 서비스(MySQL·Redis·MongoDB)가 필요 없다.
 */
@DisplayName("MeasuringChatModel - 측정용 가짜 LLM")
class MeasuringChatModelTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles("measure"))
            .withPropertyValues(
                    "spring.ai.openai.api-key=test-key-not-used",
                    "measure.ai.latency-ms=0",
                    "measure.ai.fail-rate=0.0")
            .withConfiguration(AutoConfigurations.of(
                    RestClientAutoConfiguration.class,
                    WebClientAutoConfiguration.class,
                    SpringAiRetryAutoConfiguration.class,
                    ToolCallingAutoConfiguration.class,
                    OpenAiChatAutoConfiguration.class,
                    ChatClientAutoConfiguration.class))
            .withUserConfiguration(InfraStubs.class,
                    MeasureAiSettings.class, MeasureAiRecorder.class, MeasuringChatModel.class);

    /**
     * {@code @Configuration}이 아니라 {@code @TestConfiguration}이어야 한다. 이 외부 클래스는 {@code @Test}
     * 메서드가 {@code @Nested} 안에만 있어 Spring Boot가 테스트 클래스로 인식하지 못하므로, {@code @Configuration}이면
     * 다른 {@code @SpringBootTest}의 컴포넌트 스캔에 딸려 들어가 목 {@code StringRedisTemplate}이 실제 빈을
     * 가린다({@code migrationTest}가 {@code reactionScheduler}에서 NPE로 실패했던 원인).
     */
    @TestConfiguration
    static class InfraStubs {
        @Bean
        StringRedisTemplate stringRedisTemplate() {
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            @SuppressWarnings("unchecked")
            ValueOperations<String, String> ops = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(ops);
            return redis;
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    @Nested
    @DisplayName("빈 연결")
    class Wiring {

        @Test
        @DisplayName("ChatModel 주입 지점에서 OpenAI 모델이 아니라 가짜 모델이 선택된다")
        void fakeModelIsPrimary() {
            runner.run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(ChatModel.class)).isInstanceOf(MeasuringChatModel.class);
            });
        }

        @Test
        @DisplayName("ChatClient 호출이 가짜 모델의 고정 응답을 돌려준다")
        void chatClientUsesFakeModel() {
            runner.run(context -> {
                ChatClient client = context.getBean(ChatClient.Builder.class).build();

                String content = client.prompt().user("요약해줘").call().content();

                assertThat(content).isEqualTo(MeasuringChatModel.FIXED_RESPONSE);
            });
        }
    }

    @Nested
    @DisplayName("주입 조건")
    class Injection {

        @Test
        @DisplayName("실패율 1.0이면 ChatClient 호출이 예외로 끝나고 실패로 센다")
        void failRateOne() {
            runner.run(context -> {
                context.getBean(MeasureAiSettings.class).update(0L, 1.0, null);
                ChatClient client = context.getBean(ChatClient.Builder.class).build();

                assertThatThrownBy(() -> client.prompt().user("x").call().content())
                        .hasStackTraceContaining("측정용 LLM 장애 주입");

                MeterRegistry registry = context.getBean(MeterRegistry.class);
                assertThat(registry.counter("measure_ai_calls_total", "outcome", "fail").count()).isEqualTo(1.0);
                assertThat(registry.counter("measure_ai_calls_total", "outcome", "ok").count()).isZero();
            });
        }

        @Test
        @DisplayName("지연을 주면 그만큼 호출이 걸리고, 끝나면 대기 중 호출 수가 0으로 돌아온다")
        void latencyAndInflight() {
            runner.run(context -> {
                context.getBean(MeasureAiSettings.class).update(200L, 0.0, null);
                ChatClient client = context.getBean(ChatClient.Builder.class).build();

                long start = System.nanoTime();
                client.prompt().user("x").call().content();
                long elapsedMs = (System.nanoTime() - start) / 1_000_000;

                assertThat(elapsedMs).isGreaterThanOrEqualTo(200);
                assertThat(context.getBean(MeasureAiRecorder.class).inflight()).isZero();
            });
        }

        @Test
        @DisplayName("실패로 끝난 호출도 대기 중 호출 수를 되돌린다")
        void inflightReturnsAfterFailure() {
            runner.run(context -> {
                context.getBean(MeasureAiSettings.class).update(0L, 1.0, null);
                ChatClient client = context.getBean(ChatClient.Builder.class).build();

                try {
                    client.prompt().user("x").call().content();
                } catch (RuntimeException expected) {
                    // 실패 주입
                }

                assertThat(context.getBean(MeasureAiRecorder.class).inflight()).isZero();
            });
        }

        @Test
        @DisplayName("범위를 벗어난 실패율·음수 지연은 거부한다")
        void rejectsInvalidSettings() {
            runner.run(context -> {
                MeasureAiSettings settings = context.getBean(MeasureAiSettings.class);

                assertThatThrownBy(() -> settings.update(null, 1.5, null)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> settings.update(-1L, null, null)).isInstanceOf(IllegalArgumentException.class);
            });
        }
    }
}
