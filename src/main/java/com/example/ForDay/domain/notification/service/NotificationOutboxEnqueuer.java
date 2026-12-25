package com.example.ForDay.domain.notification.service;

import com.example.ForDay.domain.notification.entity.NotificationOutbox;
import com.example.ForDay.domain.notification.repository.NotificationOutboxRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * outbox 행을 쌓는 단계에서 같은 (수신자, 기록)의 푸시를 묶는다.
 *
 * <p><b>왜 outbox 단계인가.</b> 파이프라인은 {@code outbox → 릴레이 → RabbitMQ → 컨슈머 → FCM}이다.
 * 묶음은 키별 상태와 타이머가 필요한데 RabbitMQ는 메시지를 합치지 못한다(TTL+DLX나 지연 플러그인은
 * 지연만 줄 뿐이고, 지연된 메시지는 브로커 메모리에 쌓여 256Mi 파드에 부담이다). 컨슈머에서 모으면
 * 이미 ack한 메시지가 재시작에 사라지고, Redis는 무영속이다. outbox는 이미 MySQL이라 재시작에도
 * 남는다. 또 여기서 합치면 RabbitMQ로 들어가는 메시지 수 자체가 줄어든다 - 첫 장애(알림 급증으로
 * 브로커 메모리 고갈)의 원인을 직접 줄이는 방향이다.
 *
 * <p><b>동작 (윈도우 {@value #WINDOW_SECONDS}초).</b>
 * <ul>
 *   <li>윈도우의 첫 반응은 지연 없이 즉시 발행되는 <i>선행</i> 행이 된다 - 단건은 지금과 똑같이 바로 간다.</li>
 *   <li>선행 행의 윈도우 안에 들어온 반응은 <i>후행</i> 행 하나로 합쳐지고, 윈도우가 끝난 뒤 한 번 발행된다.
 *       그래서 같은 (수신자, 기록)은 윈도우당 최대 푸시 2건이다.</li>
 * </ul>
 *
 * <p><b>동시성.</b> 선행 여부 조회는 잠금 없는 일반 조회이고, 후행 합산은 유니크 키 upsert 한 문장이다.
 * 같은 그룹의 첫 반응 둘이 동시에 들어오면 둘 다 선행이 되어 푸시가 1건 더 나갈 수 있다 - 푸시가
 * 사라지는 방향이 아니라 하나 더 가는 방향이라 허용한다(원자성을 위해 갭 락을 잡으면 데드락 위험이
 * 더 크다).
 *
 * <p><b>경계.</b> 후행 행은 윈도우 종료 + {@value #GRACE_SECONDS}초 뒤에 발행한다. 윈도우 끝나기 직전에
 * 시작한 반응 트랜잭션이 커밋 직전에 이미 발행된 행에 합산되어 그 반응의 푸시가 사라지는 일을
 * 막기 위한 여유다.
 */
@Component
@RequiredArgsConstructor
public class NotificationOutboxEnqueuer {

    static final long WINDOW_SECONDS = 60;
    static final long GRACE_SECONDS = 3;
    static final Duration WINDOW = Duration.ofSeconds(WINDOW_SECONDS);
    static final Duration GRACE = Duration.ofSeconds(GRACE_SECONDS);

    private final NotificationOutboxRepository outboxRepository;

    /**
     * @param now 현재 시각. 호출자가 넘겨 테스트에서 시간을 제어할 수 있게 한다.
     */
    // 평소에는 리액션 트랜잭션에 합류한다(REQUIRED). @Modifying 네이티브 쿼리는 쓰기 트랜잭션이
    // 필요해서, 단독 호출(테스트 등)에서도 안전하도록 명시한다.
    @Transactional
    public Result enqueue(Long notificationId, String payload, String groupKey, LocalDateTime now) {
        LocalDateTime windowStart = outboxRepository.findLatestLeadingCreatedAt(groupKey, now.minus(WINDOW));

        if (windowStart == null) {
            outboxRepository.save(NotificationOutbox.leading(notificationId, payload, groupKey));
            return Result.LEADING;
        }

        // 같은 윈도우의 후행 행은 항상 같은 batchKey를 만든다 - 윈도우 시작 시각이 키의 일부다.
        String batchKey = groupKey + "@" + windowStart;
        LocalDateTime dispatchAfter = windowStart.plus(WINDOW).plus(GRACE);
        outboxRepository.upsertTrailing(notificationId, payload, groupKey, batchKey, dispatchAfter, now);
        return Result.TRAILING;
    }

    public enum Result {
        /** 즉시 발행되는 선행 행을 만들었다. */
        LEADING,
        /** 후행 행에 합산했다(없으면 만들었다). */
        TRAILING
    }
}
