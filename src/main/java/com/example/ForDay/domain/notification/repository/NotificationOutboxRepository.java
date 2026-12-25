package com.example.ForDay.domain.notification.repository;

import com.example.ForDay.domain.notification.entity.NotificationOutbox;
import com.example.ForDay.domain.notification.type.OutboxStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface NotificationOutboxRepository extends JpaRepository<NotificationOutbox, Long> {

    // 릴레이가 이번 주기에 처리할 후보 id 목록만 가볍게 조회한다. 잠금은 여기서 걸지 않고
    // findByIdForUpdate에서 건별로 건다 - 후보 목록을 고르는 동안 락을 오래 들고 있지 않기 위해서다.
    //
    // dispatchAfter가 null이거나 이미 지난 행만 후보다. 묶음(후행) 행은 윈도우가 끝날 때까지
    // 발행 대상이 아니다(NotificationOutboxEnqueuer 참고).
    @Query("select o.id from NotificationOutbox o " +
            "where o.status = com.example.ForDay.domain.notification.type.OutboxStatus.PENDING " +
            "and (o.dispatchAfter is null or o.dispatchAfter <= :now) " +
            "order by o.id asc")
    List<Long> findPendingIds(@Param("now") LocalDateTime now, Pageable pageable);

    // 이 그룹에서 since 이후에 만들어진 가장 최근 선행(즉시 발송) 행의 생성 시각. 없으면 null.
    // 잠금 없는 일반 조회다 - FOR UPDATE로 "없는 행"을 조회하면 InnoDB가 갭 락을 잡아, 같은 그룹에
    // 동시에 반응이 들어올 때 서로의 INSERT를 막아 데드락이 날 수 있다.
    @Query("select max(o.createdAt) from NotificationOutbox o " +
            "where o.groupKey = :groupKey and o.dispatchAfter is null and o.createdAt > :since")
    LocalDateTime findLatestLeadingCreatedAt(@Param("groupKey") String groupKey, @Param("since") LocalDateTime since);

    // 묶음(후행) 행을 "없으면 생성, 있으면 합산"으로 원자적으로 반영한다. batch_key 유니크 인덱스가
    // 충돌 판정을 하므로 조회 후 갱신 방식과 달리 동시 요청에도 합산이 유실되지 않는다
    // (ReactionCount의 upsertIncreaseCount와 같은 패턴).
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO notification_outbox " +
            "(notification_id, payload, status, group_key, batch_key, dispatch_after, merged_count, created_at, updated_at) " +
            "VALUES (:notificationId, :payload, 'PENDING', :groupKey, :batchKey, :dispatchAfter, 1, :now, :now) " +
            "ON DUPLICATE KEY UPDATE merged_count = merged_count + 1, updated_at = :now",
            nativeQuery = true)
    void upsertTrailing(@Param("notificationId") Long notificationId,
                        @Param("payload") String payload,
                        @Param("groupKey") String groupKey,
                        @Param("batchKey") String batchKey,
                        @Param("dispatchAfter") LocalDateTime dispatchAfter,
                        @Param("now") LocalDateTime now);

    // 비관적 락(FOR UPDATE) - 블루-그린 전환 구간에 두 인스턴스가 동시에 폴링해도
    // 같은 행을 동시에 발행하지 못한다. 한쪽이 잠그면 다른 쪽은 대기했다가, 이미
    // PUBLISHED로 바뀐 걸 확인하고 스킵한다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from NotificationOutbox o where o.id = :id")
    Optional<NotificationOutbox> findByIdForUpdate(@Param("id") Long id);

    // measure 프로파일의 측정 결과 조회용. PENDING이 줄지 않고 쌓이는지를 보는 것이
    // 아웃박스 단계의 핵심 관찰 지표다.
    long countByStatus(OutboxStatus status);
}
