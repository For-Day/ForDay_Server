package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.activity.entity.ActivityRecommendItem;
import com.example.ForDay.domain.activity.repository.ActivityRecommendItemRepository;
import com.example.ForDay.domain.activity.service.ActivityRecommendItemService;
import com.example.ForDay.domain.hobby.dto.AiInsightResult;
import com.example.ForDay.domain.hobby.dto.response.ActivityAIRecommendResDto;
import com.example.ForDay.domain.hobby.dto.response.ActivityDto;
import com.example.ForDay.domain.hobby.dto.response.FastAPIRecommendResDto;
import com.example.ForDay.domain.hobby.dto.response.GetHomeHobbyInfoResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.repository.HobbyRepository;
import com.example.ForDay.domain.hobby.service.v1.HobbyService;
import com.example.ForDay.domain.hobby.service.v2.HobbyServiceV2;
import com.example.ForDay.domain.hobby.utils.HobbyUtil;
import com.example.ForDay.domain.hobby.validator.HobbyValidator;
import com.example.ForDay.domain.notification.service.NotificationService;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.ai.service.AiActivityRecommendService;
import com.example.ForDay.global.ai.service.AiCallCountService;
import com.example.ForDay.global.common.error.exception.CustomException;
import com.example.ForDay.global.common.error.exception.ErrorCode;
import com.example.ForDay.global.oauth.CustomUserDetails;
import com.example.ForDay.global.util.UserUtil;
import com.example.ForDay.support.TransactionProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.example.ForDay.support.TransactionProbe.inTransaction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #429 2단계 - LLM 호출이 DB 트랜잭션 밖에서 일어나는지를 진짜 스프링 프록시로 확인한다.
 *
 * <p>목만 쓰면 {@code @Transactional}이 실제로 걸리는지 알 수 없다. {@link TransactionProbe}가 아무 일도
 * 안 하는 트랜잭션 매니저를 두고 호출 시점의 트랜잭션 활성 여부를 기록한다. 같은 호출이
 * "DB 접근은 트랜잭션 안, LLM은 트랜잭션 밖"인지 한 번에 본다. 서비스 메서드에 {@code @Transactional}을
 * 도로 붙이면 이 테스트가 깨진다.
 *
 * <p>ArchUnit S6은 직접 호출만 잡는다(람다·간접 호출은 못 본다). 이 테스트는 그 한계를 실행으로 메운다.
 */
class AiCallTransactionBoundaryTest {

    private AnnotationConfigApplicationContext ctx;

    @AfterEach
    void closeContext() {
        if (ctx != null) {
            ctx.close();
        }
    }

    private static User user() {
        User user = mock(User.class);
        when(user.getId()).thenReturn("user-1");
        when(user.getSocialId()).thenReturn("social-1");
        when(user.getNickname()).thenReturn("포포");
        return user;
    }

    private static Hobby hobby(long id) {
        Hobby hobby = mock(Hobby.class);
        when(hobby.getId()).thenReturn(id);
        when(hobby.getHobbyName()).thenReturn("러닝");
        return hobby;
    }

    @Nested
    @DisplayName("홈 요약")
    class Home {

        @Test
        @DisplayName("v2: DB 조회는 트랜잭션 안에서, AI 요약(LLM)은 트랜잭션 밖에서 한다")
        void v2() {
            ctx = TransactionProbe.contextOf(HobbyServiceV2.class, HobbyHomeTransactionSupport.class);
            User user = user();
            Hobby hobby = hobby(1L);
            List<String> calls = new ArrayList<>();

            when(ctx.getBean(HobbyUtil.class).getFirstHobby(user)).thenAnswer(inv -> {
                calls.add("db:" + inTransaction());
                return hobby;
            });
            when(ctx.getBean(HobbyRepository.class).getHomeHobbyInfoV2(1L, user))
                    .thenReturn(GetHomeHobbyInfoResDto.builder().build());
            when(ctx.getBean(NotificationService.class).unreadNotificationExists(user)).thenReturn(true);
            when(ctx.getBean(HobbyAiInsightService.class).resolveInsight(user, hobby)).thenAnswer(inv -> {
                calls.add("llm:" + inTransaction());
                return new AiInsightResult("요약", true, 2);
            });

            GetHomeHobbyInfoResDto result = ctx.getBean(HobbyServiceV2.class).getHomeHobbyInfo(null, user);

            assertThat(calls).containsExactly("db:true", "llm:false");
            assertThat(result.getUserSummaryText()).isEqualTo("요약");
            assertThat(result.isUnReadNotificationExists()).isTrue();
        }

        @Test
        @DisplayName("v1: DB 조회는 트랜잭션 안에서, AI 요약(LLM)은 트랜잭션 밖에서 한다")
        void v1() {
            ctx = TransactionProbe.contextOf(Map.of("ai.max-call-limit", 3),
                    HobbyService.class, HobbyHomeTransactionSupport.class, ActivityRecommendTransactionSupport.class);
            User user = user();
            Hobby hobby = hobby(1L);
            CustomUserDetails principal = mock(CustomUserDetails.class);
            List<String> calls = new ArrayList<>();

            when(ctx.getBean(UserUtil.class).getCurrentUser(principal)).thenReturn(user);
            when(ctx.getBean(HobbyUtil.class).getLatestInProgressHobby(user)).thenAnswer(inv -> {
                calls.add("db:" + inTransaction());
                return hobby;
            });
            when(ctx.getBean(HobbyRepository.class).getHomeHobbyInfo(1L, user))
                    .thenReturn(GetHomeHobbyInfoResDto.builder().build());
            when(ctx.getBean(HobbyAiInsightService.class).resolveInsight(user, hobby)).thenAnswer(inv -> {
                calls.add("llm:" + inTransaction());
                return new AiInsightResult("요약", true, 2);
            });

            ctx.getBean(HobbyService.class).getHomeHobbyInfo(null, principal);

            assertThat(calls).containsExactly("db:true", "llm:false");
        }

        @Test
        @DisplayName("진행 중인 취미가 없으면 LLM을 부르지 않고 기본 응답을 준다")
        void 취미가_없으면_LLM을_부르지_않는다() {
            ctx = TransactionProbe.contextOf(HobbyServiceV2.class, HobbyHomeTransactionSupport.class);
            User user = user();
            when(ctx.getBean(HobbyUtil.class).getFirstHobby(user)).thenReturn(null);

            GetHomeHobbyInfoResDto result = ctx.getBean(HobbyServiceV2.class).getHomeHobbyInfo(null, user);

            assertThat(result.getInProgressHobbies()).isEmpty();
            verify(ctx.getBean(HobbyAiInsightService.class), never()).resolveInsight(any(), any());
        }
    }

    @Nested
    @DisplayName("활동 추천")
    class Recommend {

        private static ActivityDto activity() {
            return ActivityDto.builder().content("5분 달리기").description("가볍게").build();
        }

        @Test
        @DisplayName("접근 검증과 저장은 트랜잭션 안에서, 두 번의 LLM 호출은 트랜잭션 밖에서 한다")
        void LLM은_트랜잭션_밖() {
            ctx = TransactionProbe.contextOf(Map.of("ai.max-call-limit", 3),
                    HobbyService.class, HobbyHomeTransactionSupport.class, ActivityRecommendTransactionSupport.class);
            User user = user();
            Hobby hobby = hobby(7L);
            CustomUserDetails principal = mock(CustomUserDetails.class);
            List<String> calls = new ArrayList<>();

            when(ctx.getBean(UserUtil.class).getCurrentUser(principal)).thenReturn(user);
            when(ctx.getBean(HobbyValidator.class).validateHobbyAccess(7L, user)).thenAnswer(inv -> {
                calls.add("validate:" + inTransaction());
                return hobby;
            });
            when(ctx.getBean(AiCallCountService.class).increaseAndGet("social-1", 7L)).thenReturn(1);
            when(ctx.getBean(AiActivityRecommendService.class).requestActivityRecommendAI(user, hobby)).thenAnswer(inv -> {
                calls.add("llm-recommend:" + inTransaction());
                return new FastAPIRecommendResDto(List.of(activity()));
            });
            when(ctx.getBean(HobbyAiSummaryService.class).determine(user, hobby)).thenAnswer(inv -> {
                calls.add("llm-summary:" + inTransaction());
                return "";
            });
            when(ctx.getBean(HobbyRepository.class).getReferenceById(7L)).thenReturn(hobby);
            when(ctx.getBean(ActivityRecommendItemRepository.class).saveAll(anyList())).thenAnswer(inv -> {
                calls.add("save:" + inTransaction());
                return inv.getArgument(0);
            });

            ActivityAIRecommendResDto result = ctx.getBean(HobbyService.class).activityAiRecommend(7L, principal);

            assertThat(calls).containsExactly("validate:true", "llm-recommend:false", "llm-summary:false", "save:true");
            assertThat(result.getActivities()).hasSize(1);
            assertThat(result.getAiCallCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("LLM이 실패하면 저장하지 않고, 올려 둔 호출 횟수를 되돌린 뒤 AI_SERVICE_ERROR를 낸다")
        void LLM_실패() {
            ctx = TransactionProbe.contextOf(Map.of("ai.max-call-limit", 3),
                    HobbyService.class, HobbyHomeTransactionSupport.class, ActivityRecommendTransactionSupport.class);
            User user = user();
            Hobby hobby = hobby(7L);
            CustomUserDetails principal = mock(CustomUserDetails.class);

            when(ctx.getBean(UserUtil.class).getCurrentUser(principal)).thenReturn(user);
            when(ctx.getBean(HobbyValidator.class).validateHobbyAccess(7L, user)).thenReturn(hobby);
            when(ctx.getBean(AiActivityRecommendService.class).requestActivityRecommendAI(user, hobby))
                    .thenThrow(new RuntimeException("LLM down"));

            assertThatThrownBy(() -> ctx.getBean(HobbyService.class).activityAiRecommend(7L, principal))
                    .isInstanceOfSatisfying(CustomException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AI_SERVICE_ERROR));

            verify(ctx.getBean(AiCallCountService.class)).decrease("social-1", 7L);
            verify(ctx.getBean(ActivityRecommendItemRepository.class), never()).saveAll(anyList());
        }

        @Test
        @DisplayName("저장해 둔 추천 조회: 요약(LLM)을 트랜잭션 밖에서 부른다")
        void 추천_항목_조회() {
            ctx = TransactionProbe.contextOf(ActivityRecommendItemService.class);
            User user = user();
            Hobby hobby = hobby(7L);
            CustomUserDetails principal = mock(CustomUserDetails.class);
            List<String> calls = new ArrayList<>();

            when(ctx.getBean(UserUtil.class).getCurrentUser(principal)).thenReturn(user);
            when(ctx.getBean(HobbyUtil.class).getHobbyByUserId(7L, user)).thenReturn(hobby);
            when(ctx.getBean(ActivityRecommendItemRepository.class).findAllByHobbyIdAndDate(eq(7L), any(), any(), any()))
                    .thenReturn(List.of(mock(ActivityRecommendItem.class)));
            when(ctx.getBean(HobbyAiSummaryService.class).determine(user, hobby)).thenAnswer(inv -> {
                calls.add("llm-summary:" + inTransaction());
                return "";
            });

            ctx.getBean(ActivityRecommendItemService.class).getAiRecommendItems(7L, principal, null);

            assertThat(calls).containsExactly("llm-summary:false");
        }
    }
}
