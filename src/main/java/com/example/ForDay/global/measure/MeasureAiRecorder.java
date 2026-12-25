package com.example.ForDay.global.measure;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * #429 가짜 LLM 호출의 계수기. {@code measure} 프로파일 전용.
 *
 * <p>호출 수를 두 곳에 남긴다.
 * <ul>
 *   <li><b>Redis</b> - 프로세스를 강제 종료해도 남는다. 알림 측정과 같은 이유다
 *       ({@link MeasurementRecorder}). {@code /measure/ai/stats}가 읽는다.</li>
 *   <li><b>Micrometer</b> - Grafana에서 시간축으로 본다. 동시에 LLM을 기다리는 호출 수
 *       ({@code measure_ai_inflight})가 핵심이다. 트랜잭션 안에서 호출하는 구조라면 이 값이
 *       곧 DB 커넥션을 쥐고 대기하는 요청 수와 겹쳐야 한다.</li>
 * </ul>
 */
@Component
@Profile("measure")
public class MeasureAiRecorder {

    public static final String KEY_PREFIX = "measure:ai:";
    public static final String CALLS_KEY = KEY_PREFIX + "calls";
    public static final String FAILURES_KEY = KEY_PREFIX + "failures";

    private final StringRedisTemplate redisTemplate;
    private final AtomicInteger inflight = new AtomicInteger();
    private final Counter okCounter;
    private final Counter failCounter;

    public MeasureAiRecorder(StringRedisTemplate redisTemplate, MeterRegistry registry) {
        this.redisTemplate = redisTemplate;
        Gauge.builder("measure_ai_inflight", inflight, AtomicInteger::get)
                .description("LLM 응답을 기다리는 중인 호출 수")
                .register(registry);
        this.okCounter = Counter.builder("measure_ai_calls_total").tag("outcome", "ok")
                .description("가짜 LLM 호출 수").register(registry);
        this.failCounter = Counter.builder("measure_ai_calls_total").tag("outcome", "fail")
                .description("가짜 LLM 호출 수").register(registry);
    }

    public void begin() {
        inflight.incrementAndGet();
        redisTemplate.opsForValue().increment(CALLS_KEY);
    }

    public void end(boolean failed) {
        inflight.decrementAndGet();
        if (failed) {
            redisTemplate.opsForValue().increment(FAILURES_KEY);
            failCounter.increment();
        } else {
            okCounter.increment();
        }
    }

    public int inflight() {
        return inflight.get();
    }

    public long calls() {
        return read(CALLS_KEY);
    }

    public long failures() {
        return read(FAILURES_KEY);
    }

    public void reset() {
        Set<String> keys = redisTemplate.keys(KEY_PREFIX + "*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    private long read(String key) {
        String value = redisTemplate.opsForValue().get(key);
        return value == null ? 0L : Long.parseLong(value);
    }
}
