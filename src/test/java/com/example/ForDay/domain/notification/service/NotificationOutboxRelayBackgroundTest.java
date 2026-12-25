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
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 테스트 컨텍스트에서 {@link NotificationOutboxRelay}가 스스로 돌지 않는다는 것을 고정한다(#437).
 *
 * <p><b>왜 필요한가.</b> 스프링은 테스트 컨텍스트를 캐시해 클래스가 끝나도 닫지 않고, 모든 컨텍스트가
 * 같은 H2 메모리 DB({@code jdbc:h2:mem:test})를 쓴다. {@code RabbitTemplate}을 목으로 바꾼 테스트
 * ({@link NotificationOutboxRelayTest}, {@link NotificationCoalescingTest})의 컨텍스트가 캐시에 남아
 * 릴레이를 1초마다 계속 돌리면, 목이라 발행이 성공하므로 <b>다른 테스트가 만든 PENDING 행을 가로채
 * PUBLISHED로 바꾼다.</b> {@link NotificationTransactionalPublishTest}가 "outbox는 PENDING으로 남는다"에서
 * 간헐적으로 실패한 원인이다.
 *
 * <p>테스트는 {@code relay.relay()}를 직접 호출해 결정적으로 검증하므로 백그라운드 실행이 필요 없다.
 * {@code application-test.yml}이 실행 주기를 길게 늘려 두었고, 이 테스트가 그 설정이 빠지면 바로 드러내
 * 준다. 컨텍스트는 위 두 클래스와 같은 목 구성이라 새로 띄우지 않는다.
 */
class NotificationOutboxRelayBackgroundTest extends IntegrationTestSupport {

    /** 실행 주기 기본값(1초)의 두 배를 넘겨, 설정이 빠졌다면 최소 한 번은 돌았을 시간. */
    private static final long WAIT_MS = 2_500;

    @MockitoBean
    private RabbitTemplate rabbitTemplate;

    @MockitoBean
    private DiscordAlertPort discordAlertPort;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void tearDown() {
        outboxRepository.deleteAll();
    }

    @Test
    @DisplayName("릴레이를 직접 부르지 않으면 PENDING 행은 시간이 지나도 발행되지 않는다")
    void 릴레이는_테스트_컨텍스트에서_스스로_돌지_않는다() throws Exception {
        NotificationOutbox outbox = outboxRepository.saveAndFlush(NotificationOutbox.pending(1L, samplePayload()));

        Thread.sleep(WAIT_MS);

        NotificationOutbox reloaded = outboxRepository.findById(outbox.getId()).orElseThrow();
        assertThat(reloaded.getStatus())
                .as("백그라운드 릴레이가 다른 테스트의 행을 가로채면 PUBLISHED가 된다")
                .isEqualTo(OutboxStatus.PENDING);
        // 컨텍스트가 뜰 때 RabbitMessagingTemplate이 목을 한 번 건드리므로 verifyNoInteractions는 쓰지 않는다. 발행만 본다.
        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(), any(NotificationEventDto.class));
    }

    private String samplePayload() throws Exception {
        NotificationEventDto dto = NotificationEventDto.builder()
                .receiverId("receiver-id")
                .fcmTokens(List.of("sample-fcm-token"))
                .title("반응 알림")
                .body("누군가 반응을 남겼어요")
                .data(Map.of("recordId", "1"))
                .build();
        return objectMapper.writeValueAsString(dto);
    }
}
