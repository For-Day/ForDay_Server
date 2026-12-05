package com.example.ForDay.global.ai.service;

import com.example.ForDay.global.ai.document.AiCallLog;
import com.example.ForDay.global.ai.metrics.AiCallMetrics;
import com.example.ForDay.global.ai.metrics.AiCallMetricsHolder;
import com.example.ForDay.global.ai.repository.AiCallLogRepository;
import com.example.ForDay.global.ai.type.AiCallType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("AiCallLogService - AI 호출 이력 저장")
class AiCallLogServiceTest {

    @Mock private AiCallLogRepository aiCallLogRepository;

    private AiCallLogService sut;

    private AiCallLog sampleLog() {
        return AiCallLog.builder()
                .userId("user-1")
                .hobbyId(10L)
                .callType(AiCallType.HOBBY_CARD)
                .model("gpt-4o-mini")
                .temperature(0.6)
                .success(true)
                .build();
    }

    @Nested
    @DisplayName("저장이 정상적으로 되면")
    class WhenSaveSucceeds {

        @Test
        @DisplayName("리포지토리에 그대로 저장한다")
        void 저장한다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallLog log = sampleLog();

            sut.record(log);

            verify(aiCallLogRepository).save(log);
        }
    }

    @AfterEach
    void clearHolder() {
        // ThreadLocal이라 테스트 사이에 새지 않게 비운다.
        AiCallMetricsHolder.clear();
    }

    @Nested
    @DisplayName("직전 AI 호출의 지연·토큰 지표가 있으면")
    class WhenMetricsPresent {

        @Test
        @DisplayName("저장하는 로그에 지연과 토큰 수를 붙이고 값을 비운다")
        void 지표를_붙이고_비운다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallMetricsHolder.set(new AiCallMetrics(4210L, 520, 87, 607));
            AiCallLog log = sampleLog();

            sut.record(log);

            assertThat(log.getLatencyMs()).isEqualTo(4210L);
            assertThat(log.getPromptTokens()).isEqualTo(520);
            assertThat(log.getCompletionTokens()).isEqualTo(87);
            assertThat(log.getTotalTokens()).isEqualTo(607);
            // 다음 로그에 섞이면 안 된다.
            assertThat(AiCallMetricsHolder.consume()).isNull();
        }

        @Test
        @DisplayName("토큰 수 없이 지연만 있어도(실패한 호출) 지연은 남긴다")
        void 지연만_있어도_남긴다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallMetricsHolder.set(new AiCallMetrics(30000L, null, null, null));
            AiCallLog log = sampleLog();

            sut.record(log);

            assertThat(log.getLatencyMs()).isEqualTo(30000L);
            assertThat(log.getCompletionTokens()).isNull();
        }

        @Test
        @DisplayName("저장이 실패해도 값은 비워진다")
        void 저장_실패해도_비운다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallMetricsHolder.set(new AiCallMetrics(100L, 1, 2, 3));
            AiCallLog log = sampleLog();
            willThrow(new RuntimeException("Mongo 접속 실패")).given(aiCallLogRepository).save(log);

            sut.record(log);

            assertThat(AiCallMetricsHolder.consume()).isNull();
        }
    }

    @Nested
    @DisplayName("지표가 없으면")
    class WhenMetricsAbsent {

        @Test
        @DisplayName("지표 필드는 null로 두고 그대로 저장한다")
        void 지표_없이_저장한다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallLog log = sampleLog();

            sut.record(log);

            assertThat(log.getLatencyMs()).isNull();
            assertThat(log.getCompletionTokens()).isNull();
            verify(aiCallLogRepository).save(log);
        }
    }

    @Nested
    @DisplayName("MongoDB 저장이 실패하면")
    class WhenSaveFails {

        @Test
        @DisplayName("예외를 삼키고 호출자에게 전파하지 않는다")
        void 예외를_전파하지_않는다() {
            sut = new AiCallLogService(aiCallLogRepository);
            AiCallLog log = sampleLog();
            willThrow(new RuntimeException("Mongo 접속 실패")).given(aiCallLogRepository).save(log);

            assertThatCode(() -> sut.record(log)).doesNotThrowAnyException();
        }
    }
}
