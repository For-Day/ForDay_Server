package com.example.ForDay.domain.notification.service;

import com.example.ForDay.domain.notification.entity.NotificationOutbox;
import com.example.ForDay.domain.notification.repository.NotificationOutboxRepository;
import com.example.ForDay.domain.notification.service.NotificationOutboxItemPublisher.RelayResult;
import com.example.ForDay.global.rabbitmq.dto.NotificationEventDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * 묶음 행을 발행할 때 문구가 건수에 맞게 다시 만들어지는지 고정한다.
 * 스프링 컨텍스트 없이 도는 단위 테스트다.
 */
@ExtendWith(MockitoExtension.class)
class NotificationOutboxItemPublisherTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private NotificationOutboxRepository outboxRepository;

    @Mock
    private NotificationEventDispatcher eventDispatcher;

    private NotificationOutboxItemPublisher publisher() {
        return new NotificationOutboxItemPublisher(outboxRepository, eventDispatcher, objectMapper);
    }

    @Test
    @DisplayName("2건 이상 묶인 행은 '○○님 외 N명' 문구로 발행하고 알림 id는 그대로 유지한다")
    void 묶인_행은_묶음_문구로_발행된다() throws Exception {
        NotificationOutbox outbox = outboxWithMergedCount(3);
        given(outboxRepository.findByIdForUpdate(1L)).willReturn(Optional.of(outbox));

        RelayResult result = publisher().publish(1L);

        ArgumentCaptor<NotificationEventDto> captor = ArgumentCaptor.forClass(NotificationEventDto.class);
        verify(eventDispatcher).dispatch(captor.capture());
        NotificationEventDto sent = captor.getValue();
        assertThat(sent.getTitle()).isEqualTo("내 기록에 새로운 반응!");
        assertThat(sent.getBody()).isEqualTo("나님 외 2명이 내 기록에 반응을 남겼어요.");
        // 컨슈머의 중복 방지 키와 FCM data(landingUrl 등)는 바뀌지 않는다.
        assertThat(sent.getNotificationId()).isEqualTo(7L);
        assertThat(sent.getData()).containsEntry("recordId", "100");
        assertThat(sent.getFcmTokens()).containsExactly("token");
        assertThat(outbox.isPublished()).isTrue();
        assertThat(result).isEqualTo(RelayResult.NOOP);
    }

    @Test
    @DisplayName("1건뿐인 행은 원래 문구 그대로 발행한다")
    void 단건_행은_문구를_바꾸지_않는다() throws Exception {
        NotificationOutbox outbox = outboxWithMergedCount(1);
        given(outboxRepository.findByIdForUpdate(1L)).willReturn(Optional.of(outbox));

        publisher().publish(1L);

        ArgumentCaptor<NotificationEventDto> captor = ArgumentCaptor.forClass(NotificationEventDto.class);
        verify(eventDispatcher).dispatch(captor.capture());
        assertThat(captor.getValue().getTitle()).isEqualTo("나");
        assertThat(captor.getValue().getBody()).isEqualTo("원래 문구");
    }

    private NotificationOutbox outboxWithMergedCount(int mergedCount) throws Exception {
        NotificationEventDto dto = NotificationEventDto.builder()
                .notificationId(7L)
                .receiverId("receiver-1")
                .fcmTokens(List.of("token"))
                .title("나") // 윈도우 안 첫 반응 발신자의 닉네임
                .body("원래 문구")
                .data(Map.of("recordId", "100"))
                .build();
        NotificationOutbox outbox = NotificationOutbox.leading(7L, objectMapper.writeValueAsString(dto), "receiver-1:100");
        ReflectionTestUtils.setField(outbox, "mergedCount", mergedCount);
        return outbox;
    }
}
