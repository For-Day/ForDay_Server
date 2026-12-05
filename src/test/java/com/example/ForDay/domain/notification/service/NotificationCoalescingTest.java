package com.example.ForDay.domain.notification.service;

import com.example.ForDay.domain.notification.entity.NotificationOutbox;
import com.example.ForDay.domain.notification.repository.NotificationOutboxRepository;
import com.example.ForDay.domain.notification.type.OutboxStatus;
import com.example.ForDay.global.port.DiscordAlertPort;
import com.example.ForDay.global.rabbitmq.dto.NotificationEventDto;
import com.example.ForDay.support.IntegrationTestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 푸시 묶음(coalescing) 동작을 고정하는 테스트.
 *
 * <p>판정 규칙(선행/후행)과 SQL은 {@link NotificationOutboxEnqueuerTest}(Redis/MongoDB 불필요)가,
 * 문구는 {@link NotificationOutboxItemPublisherTest}가 검증한다. 여기서는 실제 릴레이를 거쳐
 * "선행은 즉시, 후행은 시각이 지난 뒤에만, 묶음과 무관한 기존 행은 그대로" 나가는 전체 연결을 본다.
 */
class NotificationCoalescingTest extends IntegrationTestSupport {

    private static final String GROUP = "receiver-1:100";

    @MockitoBean
    private RabbitTemplate rabbitTemplate;

    @MockitoBean
    private DiscordAlertPort discordAlertPort;

    @Autowired
    private NotificationOutboxEnqueuer enqueuer;

    @Autowired
    private NotificationOutboxRelay relay;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void tearDown() {
        outboxRepository.deleteAll();
    }

    @Nested
    @DisplayName("릴레이 - 발행 시점과 묶음 문구")
    class Relay {

        @Test
        @DisplayName("선행 행은 즉시 발행되고, 아직 시각이 안 된 후행 행은 발행되지 않는다")
        void 후행_행은_윈도우가_끝나기_전에는_발행되지_않는다() throws Exception {
            LocalDateTime base = now();
            enqueuer.enqueue(1L, payload("가", 1L), GROUP, base);
            enqueuer.enqueue(2L, payload("나", 2L), GROUP, base.plusSeconds(10));

            relay.relay();

            // 선행 1건만 나갔다. 후행은 PENDING으로 남는다.
            verify(rabbitTemplate, times(1)).convertAndSend(anyString(), anyString(), any(NotificationEventDto.class));
            assertThat(outboxRepository.countByStatus(OutboxStatus.PENDING)).isEqualTo(1);
            assertThat(outboxRepository.countByStatus(OutboxStatus.PUBLISHED)).isEqualTo(1);
        }

        @Test
        @DisplayName("시각이 지난 묶음 행은 '○○님 외 N명' 문구로 한 번 발행된다")
        void 시각이_지난_묶음_행은_묶음_문구로_발행된다() throws Exception {
            // 윈도우가 이미 끝난 상황을 직접 만든다: 후행 행의 발행 시각을 과거로 둔다.
            LocalDateTime past = now().minusMinutes(5);
            outboxRepository.upsertTrailing(2L, payload("나", 2L), GROUP, GROUP + "@past", past, past);
            outboxRepository.upsertTrailing(3L, payload("다", 3L), GROUP, GROUP + "@past", past, past);
            outboxRepository.upsertTrailing(4L, payload("라", 4L), GROUP, GROUP + "@past", past, past);

            relay.relay();

            ArgumentCaptor<NotificationEventDto> captor = ArgumentCaptor.forClass(NotificationEventDto.class);
            verify(rabbitTemplate, times(1)).convertAndSend(anyString(), anyString(), captor.capture());
            NotificationEventDto sent = captor.getValue();
            assertThat(sent.getBody()).isEqualTo("나님 외 2명이 내 기록에 반응을 남겼어요.");
            // 컨슈머의 중복 방지 키는 윈도우 안 첫 반응의 알림 id다.
            assertThat(sent.getNotificationId()).isEqualTo(2L);
            assertThat(outboxRepository.countByStatus(OutboxStatus.PENDING)).isZero();
        }

        @Test
        @DisplayName("묶이지 않은 단건 후행 행은 원래 단건 문구 그대로 발행된다")
        void 단건_후행_행은_문구를_바꾸지_않는다() throws Exception {
            LocalDateTime past = now().minusMinutes(5);
            outboxRepository.upsertTrailing(2L, payload("나", 2L), GROUP, GROUP + "@single", past, past);

            relay.relay();

            ArgumentCaptor<NotificationEventDto> captor = ArgumentCaptor.forClass(NotificationEventDto.class);
            verify(rabbitTemplate, times(1)).convertAndSend(anyString(), anyString(), captor.capture());
            assertThat(captor.getValue().getBody()).isEqualTo("원래 문구");
        }

        @Test
        @DisplayName("묶음과 무관한 기존 행(group_key, dispatch_after가 null)은 그대로 즉시 발행된다")
        void 묶음과_무관한_기존_행은_영향받지_않는다() throws Exception {
            outboxRepository.saveAndFlush(NotificationOutbox.pending(9L, payload("가", 9L)));

            relay.relay();

            verify(rabbitTemplate, times(1)).convertAndSend(anyString(), anyString(), any(NotificationEventDto.class));
            verify(discordAlertPort, never()).send(anyString());
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneId.of("Asia/Seoul"));
    }

    private String payload(String senderNickname, Long notificationId) throws Exception {
        NotificationEventDto dto = NotificationEventDto.builder()
                .notificationId(notificationId)
                .receiverId("receiver-1")
                .fcmTokens(List.of("token"))
                .title(senderNickname)
                .body("원래 문구")
                .data(Map.of("recordId", "100"))
                .build();
        return objectMapper.writeValueAsString(dto);
    }
}
