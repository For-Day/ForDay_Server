package com.example.ForDay.global.measure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * #429 AI 호출 측정의 주입 조건. {@code measure} 프로파일 전용.
 *
 * <p>LLM 지연·실패율을 앱 재기동 없이 바꿀 수 있게 런타임 값으로 둔다. 알림 측정은 단계마다
 * 설정값을 바꿔 재기동했지만, 이번에는 한 번 띄운 인스턴스에서 2초 → 5초 → 100% 실패를
 * 연달아 돌린다 - JVM 예열 상태가 같아야 조건 간 비교가 성립하기 때문이다.
 *
 * <p>현재 값은 {@code GET /measure/ai/stats}에 그대로 나온다. 캡처 화면에 측정 조건이 같이
 * 찍히도록 하기 위함이다.
 */
@Component
@Profile("measure")
public class MeasureAiSettings {

    private volatile long latencyMs;
    private volatile double failRate;
    private volatile long s3CopyLatencyMs;

    public MeasureAiSettings(
            @Value("${measure.ai.latency-ms:2000}") long latencyMs,
            @Value("${measure.ai.fail-rate:0.0}") double failRate,
            @Value("${measure.ai.s3-copy-latency-ms:0}") long s3CopyLatencyMs) {
        this.latencyMs = latencyMs;
        this.failRate = failRate;
        this.s3CopyLatencyMs = s3CopyLatencyMs;
    }

    public long latencyMs() {
        return latencyMs;
    }

    public double failRate() {
        return failRate;
    }

    public long s3CopyLatencyMs() {
        return s3CopyLatencyMs;
    }

    /** null인 값은 바꾸지 않는다. */
    public void update(Long latencyMs, Double failRate, Long s3CopyLatencyMs) {
        if (latencyMs != null) {
            if (latencyMs < 0) {
                throw new IllegalArgumentException("latencyMs는 0 이상이어야 합니다.");
            }
            this.latencyMs = latencyMs;
        }
        if (failRate != null) {
            if (failRate < 0.0 || failRate > 1.0) {
                throw new IllegalArgumentException("failRate는 0.0~1.0이어야 합니다.");
            }
            this.failRate = failRate;
        }
        if (s3CopyLatencyMs != null) {
            if (s3CopyLatencyMs < 0) {
                throw new IllegalArgumentException("s3CopyLatencyMs는 0 이상이어야 합니다.");
            }
            this.s3CopyLatencyMs = s3CopyLatencyMs;
        }
    }
}
