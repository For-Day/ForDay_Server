package com.example.ForDay.domain.activity.service;

import com.example.ForDay.domain.activity.entity.Activity;
import com.example.ForDay.domain.activity.repository.ActivityRepository;
import com.example.ForDay.domain.hobby.dto.request.RecordActivityReqDto;
import com.example.ForDay.domain.hobby.dto.response.RecordActivityResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.service.HobbyCardService;
import com.example.ForDay.domain.record.entity.ActivityRecord;
import com.example.ForDay.domain.record.repository.ActivityRecordRepository;
import com.example.ForDay.domain.record.service.TodayRecordRedisService;
import com.example.ForDay.domain.record.type.RecordVisibility;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.oauth.CustomUserDetails;
import com.example.ForDay.global.util.UserUtil;
import com.example.ForDay.support.TransactionProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.example.ForDay.support.TransactionProbe.inTransaction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #429 2단계 - 완주 기록: 기록을 먼저 커밋하고, 취미 카드(LLM)는 트랜잭션 밖에서 만든다.
 *
 * <p>검증하는 것: ① LLM이 트랜잭션 밖이다 ② 카드 생성이 실패해도 기록은 남고 응답은 성공이다
 * ③ 완주가 아니면 카드를 만들지 않는다. 진짜 스프링 프록시와 {@link TransactionProbe}를 쓴다.
 */
class ActivityRecordTransactionBoundaryTest {

    private AnnotationConfigApplicationContext ctx;

    @AfterEach
    void closeContext() {
        if (ctx != null) {
            ctx.close();
        }
    }

    /** 기록 한 번이 일어나는 상황. 스티커 수와 목표일만 바꿔 완주 여부를 가른다. */
    private final class Scenario {
        final User user = mock(User.class);
        final Hobby hobby = mock(Hobby.class);
        final CustomUserDetails principal = mock(CustomUserDetails.class);
        final List<String> calls = new ArrayList<>();

        Scenario(int stickerNum) {
            ctx = TransactionProbe.contextOf(ActivityService.class, ActivityRecordTransactionSupport.class);
            Activity activity = mock(Activity.class);

            when(user.getId()).thenReturn("user-1");
            when(hobby.getId()).thenReturn(10L);
            when(hobby.getCurrentStickerNum()).thenReturn(stickerNum);
            when(hobby.getGoalDays()).thenReturn(66);
            when(hobby.isStickerFull()).thenReturn(stickerNum == 66);
            when(activity.getHobby()).thenReturn(hobby);
            when(activity.getContent()).thenReturn("달리기");

            when(ctx.getBean(UserUtil.class).getCurrentUser(principal)).thenReturn(user);
            when(ctx.getBean(ActivityRepository.class).findByIdAndUserIdWithHobby(5L, "user-1"))
                    .thenReturn(Optional.of(activity));
            when(ctx.getBean(ActivityRecordRepository.class).save(any(ActivityRecord.class))).thenAnswer(inv -> {
                calls.add("record-save:" + inTransaction());
                return inv.getArgument(0);
            });
        }

        RecordActivityReqDto request() {
            return new RecordActivityReqDto("STAR", "메모", null, RecordVisibility.PUBLIC);
        }

        RecordActivityResDto run() {
            return ctx.getBean(ActivityService.class).recordActivity(5L, request(), principal);
        }
    }

    @Test
    @DisplayName("완주 기록: 기록 저장은 트랜잭션 안에서, 취미 카드(LLM)는 트랜잭션 밖에서 만든다")
    void 완주_카드는_트랜잭션_밖() {
        Scenario s = new Scenario(66);
        when(ctx.getBean(HobbyCardService.class).createHobbyCard(s.user, s.hobby)).thenAnswer(inv -> {
            s.calls.add("card:" + inTransaction());
            return null;
        });

        RecordActivityResDto result = s.run();

        assertThat(s.calls).containsExactly("record-save:true", "card:false");
        assertThat(result.isExtensionCheckRequired()).isTrue();
        verify(ctx.getBean(TodayRecordRedisService.class)).markAsRecorded("user-1", 10L);
    }

    @Test
    @DisplayName("카드 생성이 실패해도 기록은 남고, 응답은 성공이다 (이전에는 502와 함께 기록까지 롤백)")
    void 카드_실패에도_기록은_남는다() {
        Scenario s = new Scenario(66);
        when(ctx.getBean(HobbyCardService.class).createHobbyCard(s.user, s.hobby))
                .thenThrow(new RuntimeException("LLM down"));

        RecordActivityResDto result = s.run();

        verify(ctx.getBean(ActivityRecordRepository.class)).save(any(ActivityRecord.class));
        assertThat(result.getHobbyId()).isEqualTo(10L);
        assertThat(result.isExtensionCheckRequired()).isTrue();
        // 기록을 되돌리거나 "오늘 기록함"을 지우지 않는다 - 지우면 같은 날 다시 기록해 스티커가 이중으로 쌓인다
        verify(ctx.getBean(TodayRecordRedisService.class), never()).deleteTodayRecordKey(any(), any());
    }

    @Test
    @DisplayName("완주가 아닌 기록은 카드를 만들지 않는다")
    void 완주가_아니면_카드_없음() {
        Scenario s = new Scenario(30);

        RecordActivityResDto result = s.run();

        assertThat(result.isExtensionCheckRequired()).isFalse();
        verify(ctx.getBean(HobbyCardService.class), never()).createHobbyCard(any(), any());
        assertThat(s.calls).containsExactly("record-save:true");
    }
}
