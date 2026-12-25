package com.example.ForDay.domain.notification.service;

import com.example.ForDay.domain.notification.entity.NotificationOutbox;
import com.example.ForDay.domain.notification.repository.NotificationOutboxRepository;
import com.example.ForDay.domain.notification.service.NotificationOutboxEnqueuer.Result;
import com.example.ForDay.global.config.querydsl.QuerydslConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 푸시 묶음(coalescing)의 판정 규칙과 SQL을 고정하는 테스트.
 *
 * <p>같은 (수신자, 기록)에서 윈도우의 첫 반응은 즉시 나가는 선행 행이 되고, 윈도우 안의 이후 반응은
 * 후행 행 하나로 합쳐진다. 시간은 {@code enqueue}의 {@code now} 인자로 제어한다(선행 행의 createdAt은
 * 실제 저장 시각이라 base와 수 ms 이내다).
 *
 * <p>{@code @DataJpaTest}로 H2(MySQL 모드)만 쓴다 - Redis/MongoDB 없이 어디서든 빠르게 돈다.
 * {@code replace = NONE}이 필요하다: 기본 임베디드 H2로 바뀌면 MySQL 모드가 사라져
 * {@code INSERT ... ON DUPLICATE KEY UPDATE}가 실패한다. 릴레이까지 이어지는 전체 연결은
 * {@link NotificationCoalescingTest}가 검증한다.
 *
 * <p>{@code @Nested}를 쓰지 않는다: 중첩 클래스에서는 {@code @DataJpaTest}의 테스트 트랜잭션(자동 롤백)이
 * 적용되지 않아 테스트 사이에 행이 남았다(앞 테스트의 선행 행을 뒤 테스트가 윈도우 시작으로 잡았다).
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({QuerydslConfig.class, NotificationOutboxEnqueuer.class, NotificationOutboxEnqueuerTest.RepositoryScanConfig.class})
class NotificationOutboxEnqueuerTest {

    private static final String GROUP = "receiver-1:100";

    // 슬라이스 기본 설정은 앱 전체의 JPA 리포지토리를 스캔한다. 그중 ActivityRecordRepositoryImpl 같은
    // 커스텀 구현체는 서비스 빈(ReactionRankingService 등)을 요구해서 슬라이스에서는 만들 수 없다.
    // 이 테스트가 쓰는 알림 리포지토리 패키지만 스캔하도록 좁힌다.
    @TestConfiguration
    @EnableJpaRepositories(basePackageClasses = NotificationOutboxRepository.class)
    static class RepositoryScanConfig {
    }

    @Autowired
    private NotificationOutboxEnqueuer enqueuer;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    // ---- enqueue: 선행/후행 판정 ----

    @Test
    @DisplayName("윈도우의 첫 반응은 지연 없이 즉시 발행되는 선행 행이 된다")
    void 첫_반응은_선행_행이다() {
        Result result = enqueuer.enqueue(1L, "p1", GROUP, now());

        assertThat(result).isEqualTo(Result.LEADING);
        List<NotificationOutbox> rows = outboxRepository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getDispatchAfter()).isNull();
        assertThat(rows.get(0).getBatchKey()).isNull();
        assertThat(rows.get(0).getMergedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("윈도우 안의 반응은 새 행을 만들지 않고 후행 행 하나로 합산된다")
    void 윈도우_안의_반응은_후행_행으로_합쳐진다() {
        LocalDateTime base = now();
        enqueuer.enqueue(1L, "p1", GROUP, base);

        Result second = enqueuer.enqueue(2L, "p2", GROUP, base.plusSeconds(10));
        Result third = enqueuer.enqueue(3L, "p3", GROUP, base.plusSeconds(20));
        Result fourth = enqueuer.enqueue(4L, "p4", GROUP, base.plusSeconds(30));

        assertThat(List.of(second, third, fourth)).containsOnly(Result.TRAILING);

        // 4건의 반응이 outbox 행 2개(선행 1 + 후행 1)로 줄어든다.
        List<NotificationOutbox> rows = outboxRepository.findAll();
        assertThat(rows).hasSize(2);

        NotificationOutbox trailing = rows.stream().filter(r -> r.getBatchKey() != null).findFirst().orElseThrow();
        assertThat(trailing.getMergedCount()).isEqualTo(3);
        // 후행 행의 대표 알림은 윈도우 안의 첫 반응이다.
        assertThat(trailing.getNotificationId()).isEqualTo(2L);
        // 발행 시각 = 선행 시작 + 윈도우 + 여유. 윈도우가 끝나기 전에는 발행되지 않는다.
        assertThat(trailing.getDispatchAfter()).isAfter(base.plusSeconds(60));
    }

    @Test
    @DisplayName("윈도우가 끝난 뒤의 반응은 다시 선행 행이 된다")
    void 윈도우_이후의_반응은_새_선행_행이다() {
        LocalDateTime base = now();
        enqueuer.enqueue(1L, "p1", GROUP, base);

        Result result = enqueuer.enqueue(2L, "p2", GROUP, base.plusSeconds(61));

        assertThat(result).isEqualTo(Result.LEADING);
        assertThat(outboxRepository.findAll()).hasSize(2)
                .allSatisfy(row -> assertThat(row.getDispatchAfter()).isNull());
    }

    @Test
    @DisplayName("다른 그룹(다른 수신자나 다른 기록)의 반응은 서로 묶이지 않는다")
    void 다른_그룹은_독립적이다() {
        LocalDateTime base = now();

        Result a = enqueuer.enqueue(1L, "p1", "receiver-1:100", base);
        Result b = enqueuer.enqueue(2L, "p2", "receiver-1:200", base.plusSeconds(1));
        Result c = enqueuer.enqueue(3L, "p3", "receiver-2:100", base.plusSeconds(2));

        assertThat(List.of(a, b, c)).containsOnly(Result.LEADING);
        assertThat(outboxRepository.findAll()).hasSize(3);
    }

    // ---- findPendingIds: 발행 대상 조회 ----

    @Test
    @DisplayName("발행 시각이 아직 안 된 후행 행은 후보에서 빠진다")
    void 시각이_안_된_후행_행은_후보가_아니다() {
        LocalDateTime base = now();
        enqueuer.enqueue(1L, "p1", GROUP, base);                    // 선행 - 즉시 대상
        enqueuer.enqueue(2L, "p2", GROUP, base.plusSeconds(10));    // 후행 - 63초 뒤

        List<Long> candidates = outboxRepository.findPendingIds(base.plusSeconds(30), PageRequest.of(0, 100));

        assertThat(candidates).hasSize(1);
    }

    @Test
    @DisplayName("윈도우 + 여유 시간이 지나면 후행 행도 후보가 된다")
    void 시각이_지난_후행_행은_후보다() {
        LocalDateTime base = now();
        enqueuer.enqueue(1L, "p1", GROUP, base);
        enqueuer.enqueue(2L, "p2", GROUP, base.plusSeconds(10));

        // 60초 윈도우 직후에는 아직 여유(3초) 때문에 발행되지 않는다.
        assertThat(outboxRepository.findPendingIds(base.plusSeconds(61), PageRequest.of(0, 100))).hasSize(1);
        // 여유까지 지나면 선행 + 후행 둘 다 후보.
        assertThat(outboxRepository.findPendingIds(base.plusSeconds(64), PageRequest.of(0, 100))).hasSize(2);
    }

    @Test
    @DisplayName("묶음과 무관한 기존 행(dispatch_after가 null)은 항상 후보다")
    void 기존_행은_항상_후보다() {
        outboxRepository.saveAndFlush(NotificationOutbox.pending(9L, "legacy"));

        assertThat(outboxRepository.findPendingIds(now(), PageRequest.of(0, 100))).hasSize(1);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneId.of("Asia/Seoul"));
    }
}
