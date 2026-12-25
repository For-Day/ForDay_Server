package com.example.ForDay.domain.notification.entity;

import com.example.ForDay.domain.notification.type.OutboxStatus;
import com.example.ForDay.global.common.mapped.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Outbox 패턴의 발행 대기 행. {@code Notification} 저장과 같은 트랜잭션 안에서 함께 커밋되어,
 * "알림은 저장됐는데 발행 사실이 어디에도 안 남는" 상황을 막는다.
 *
 * <p>{@code NotificationOutboxRelay}가 주기적으로 PENDING 행을 읽어 RabbitMQ로 발행한다.
 * 발행 성공 행은 삭제하지 않고 {@link OutboxStatus#PUBLISHED}로 남겨 장애 디버깅 추적성을
 * 확보한다(정리 배치는 필요해지면 별도로 추가).
 *
 * <p>배경: {@code docs/adr/0002-notification-publish-after-commit.md}
 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(
        name = "notification_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_outbox_batch_key", columnNames = "batch_key"),
        indexes = @Index(name = "idx_outbox_group_created", columnList = "group_key, created_at")
)
public class NotificationOutbox extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "notification_outbox_id")
    private Long id;

    // Notification.id 참조. FK 매핑이 아니라 평범한 Long이다 — 이 행의 유일한 책임은
    // "발행해야 할 일이 있다/없다"이지 Notification과의 연관관계 탐색이 아니다.
    @Column(nullable = false)
    private Long notificationId;

    // NotificationEventDto를 직렬화한 JSON. 릴레이가 이걸 그대로 역직렬화해 발행한다.
    //
    // columnDefinition을 명시한다. @Lob만 붙이고 length를 생략하면 Hibernate 6은 기본
    // length(255)를 적용해 MySQL에서 tinytext(상한 255바이트)를 만든다. 실제 페이로드는
    // FCM 토큰과 landingUrl이 들어가 400바이트 안팎이라, 이 상태에서는 outbox 삽입이
    // "Data too long for column 'payload'"로 100% 실패한다 - 부하 테스트에서 발견했다.
    //
    // 스키마는 V2__outbox_payload_to_longtext.sql이 LONGTEXT로 맞춘다. 이 선언과
    // 마이그레이션은 함께 움직여야 한다 - 한쪽만 바꾸면 ddl-auto: validate가 기동을 거부한다.
    @Lob
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OutboxStatus status;

    private LocalDateTime publishedAt;

    // 최초 실패 시각. null이면 아직 실패한 적이 없다 - Discord "최초 실패" edge-trigger 판단 기준.
    private LocalDateTime failedAt;

    // ---- 푸시 묶음(coalescing) ----
    // 같은 (수신자, 기록)에 반응이 연달아 달릴 때 푸시를 건건이 보내지 않기 위한 필드들이다.
    // 모두 묶음과 무관한 행(과거 행, 다른 종류 알림)에서는 기본값 그대로다.

    // "수신자id:기록id". 묶음 대상을 식별한다. null이면 묶음과 무관한 행.
    @Column(length = 100)
    private String groupKey;

    // 묶음(후행) 행의 중복 판별 키 = groupKey + 선행 행의 윈도우 시작 시각. 유니크 인덱스가 걸려
    // 있어 INSERT ... ON DUPLICATE KEY UPDATE 한 문장으로 "없으면 만들고 있으면 합산"이 원자적이다.
    // 선행 행(즉시 발송)은 null이다 - MySQL 유니크 인덱스는 NULL을 여러 개 허용한다.
    @Column(length = 150)
    private String batchKey;

    // 이 시각 이후에만 릴레이가 발행한다. null이면 즉시 발행 대상(선행 행, 묶음과 무관한 행).
    private LocalDateTime dispatchAfter;

    // 이 행이 대표하는 반응 수. 1이면 단건 푸시, 2 이상이면 "○○님 외 N명" 묶음 푸시.
    @Column(nullable = false)
    private int mergedCount = 1;

    private NotificationOutbox(Long notificationId, String payload) {
        this.notificationId = notificationId;
        this.payload = payload;
        this.status = OutboxStatus.PENDING;
    }

    public static NotificationOutbox pending(Long notificationId, String payload) {
        return new NotificationOutbox(notificationId, payload);
    }

    /** 묶음 윈도우의 첫 반응 - 지연 없이 즉시 발행하되, 이후 반응을 묶을 기준점이 된다. */
    public static NotificationOutbox leading(Long notificationId, String payload, String groupKey) {
        NotificationOutbox outbox = new NotificationOutbox(notificationId, payload);
        outbox.groupKey = groupKey;
        return outbox;
    }

    public boolean isMerged() {
        return mergedCount > 1;
    }

    public boolean isPublished() {
        return status == OutboxStatus.PUBLISHED;
    }

    public boolean hadFailed() {
        return failedAt != null;
    }

    public void markPublished() {
        this.status = OutboxStatus.PUBLISHED;
        this.publishedAt = LocalDateTime.now();
    }

    // 이미 실패한 적이 있으면 갱신하지 않는다 - failedAt은 "최초 실패 시각"이어야
    // edge-trigger(처음 실패할 때만 알림)가 성립한다.
    public void markFailed() {
        if (this.failedAt == null) {
            this.failedAt = LocalDateTime.now();
        }
    }
}
