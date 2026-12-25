package com.example.ForDay.global.ai.metrics;

/**
 * 방금 끝난 AI 호출의 {@link AiCallMetrics}를 같은 스레드의 로그 저장 지점까지 전달한다.
 *
 * <p><b>왜 ThreadLocal인가.</b> 지연·토큰은 ChatClient 어드바이저({@link AiCallMetricsAdvisor})에서만
 * 알 수 있는데, 호출 지점(Ai*Service)은 {@code entity()}/{@code content()}로 응답을 이미 벗겨
 * 받아서 어드바이저가 본 {@code ChatResponse}에 접근할 수 없다. 호출 지점마다 응답 타입을 바꾸면
 * 서비스 4곳과 테스트 4곳을 다 고쳐야 한다. 모든 호출이 동기(같은 스레드에서 호출 → 곧바로 로그
 * 저장)라서, 어드바이저가 값을 두고 {@code AiCallLogService#record}가 꺼내 가는 방식으로 호출 지점을
 * 그대로 둔다.
 *
 * <p><b>오귀속 방지.</b> 어드바이저가 매 호출 <i>시작 시</i> 값을 비운다. 로그를 남기지 않는 호출(신고 심사
 * 등)이 값을 남기고 끝나도, 같은 스레드의 다음 호출이 시작하면서 지워지므로 다른 호출의 로그에 붙지 않는다.
 * 이 클래스의 값은 "마지막 AI 호출의 것"이라는 가정 위에 있다 - 비동기로 로그를 저장하게 바꾸면 이 방식은
 * 깨진다(그때는 응답 타입을 바꿔 값을 직접 넘겨야 한다).
 */
public final class AiCallMetricsHolder {

    private static final ThreadLocal<AiCallMetrics> CURRENT = new ThreadLocal<>();

    private AiCallMetricsHolder() {
    }

    public static void set(AiCallMetrics metrics) {
        CURRENT.set(metrics);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 값을 꺼내고 비운다. 없으면 null. */
    public static AiCallMetrics consume() {
        AiCallMetrics metrics = CURRENT.get();
        CURRENT.remove();
        return metrics;
    }
}
