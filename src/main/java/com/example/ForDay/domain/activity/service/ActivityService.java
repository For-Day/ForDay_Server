package com.example.ForDay.domain.activity.service;

import com.example.ForDay.domain.activity.dto.ActivityRecordCollectInfo;
import com.example.ForDay.domain.activity.dto.request.UpdateActivityReqDto;
import com.example.ForDay.domain.activity.dto.response.GetRecentActivityListResDto;
import com.example.ForDay.domain.activity.entity.Activity;
import com.example.ForDay.domain.activity.repository.ActivityBulkRepository;
import com.example.ForDay.domain.activity.repository.ActivityRepository;
import com.example.ForDay.domain.activity.service.ActivityRecordTransactionSupport.RecordedActivity;
import com.example.ForDay.domain.activity.utils.ActivityUtil;
import com.example.ForDay.domain.friend.repository.FriendRelationRepository;
import com.example.ForDay.domain.friend.type.FriendRelationStatus;
import com.example.ForDay.domain.hobby.dto.request.AddActivityReqDto;
import com.example.ForDay.domain.hobby.dto.request.RecordActivityReqDto;
import com.example.ForDay.domain.hobby.dto.response.AddActivityResDto;
import com.example.ForDay.domain.hobby.dto.response.CollectActivityResDto;
import com.example.ForDay.domain.hobby.dto.response.RecordActivityResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.service.HobbyCardService;
import com.example.ForDay.domain.hobby.utils.HobbyUtil;
import com.example.ForDay.domain.record.service.StickerInfoCacheService;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.common.error.exception.CustomException;
import com.example.ForDay.global.common.error.exception.ErrorCode;
import com.example.ForDay.global.common.response.dto.MessageResDto;
import com.example.ForDay.global.common.response.message.ActivitySuccessCode;
import com.example.ForDay.global.oauth.CustomUserDetails;
import com.example.ForDay.global.util.UserUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityService {
    private static final Integer STICKER_COMPLETE_COUNT = 66;

    private final UserUtil userUtil;
    private final ActivityRepository activityRepository;
    private final FriendRelationRepository friendRelationRepository;
    private final HobbyUtil hobbyUtil;
    private final HobbyCardService hobbyCardService;
    private final ActivityUtil activityUtil;
    private final ActivityBulkRepository activityBulkRepository;
    private final StickerInfoCacheService recordRedisService;
    private final ActivityCacheService activityCacheService;
    private final ActivityRecordTransactionSupport activityRecordTransactionSupport;

    /**
     * 트랜잭션을 걸지 않는다. 기록 저장(Tx)을 먼저 커밋하고, 스티커 66개를 채운 경우에만 트랜잭션 밖에서
     * 취미 카드(LLM)를 만든다(#429). 카드 생성이 실패해도 이미 커밋된 기록은 롤백되지 않는다.
     */
    public RecordActivityResDto recordActivity(Long activityId, RecordActivityReqDto reqDto, CustomUserDetails user) {
        User currentUser = userUtil.getCurrentUser(user);
        log.info("[RecordActivity] 시작 - UserId: {}, ActivityId: {}", currentUser.getId(), activityId);

        RecordedActivity recorded = activityRecordTransactionSupport.record(activityId, reqDto, currentUser);
        Hobby hobby = recorded.hobby();

        recordRedisService.evictRecordCache(hobby.getId(), currentUser.getId());
        if (recorded.stickerFull()) {
            log.info("[RecordActivity] 취미 완주 달성! 취미 카드 생성을 시작합니다. HobbyId: {}", hobby.getId());
            createHobbyCard(hobby, currentUser);
        }

        return RecordActivityResDto.of(hobby, recorded.activityRecord(), recorded.activity(), reqDto.getSticker(), isCheckStickerFull(hobby));
    }

    /** {@link #recordActivity}와 같은 구조의 테스트용 변형. */
    public RecordActivityResDto testRecordActivity(Long activityId, RecordActivityReqDto reqDto, CustomUserDetails user) {
        User currentUser = userUtil.getCurrentUser(user);

        RecordedActivity recorded = activityRecordTransactionSupport.testRecord(activityId, reqDto, currentUser);
        Hobby hobby = recorded.hobby();

        recordRedisService.evictRecordCache(hobby.getId(), currentUser.getId());
        if (recorded.stickerFull()) {
            createHobbyCard(hobby, currentUser);
        }

        return RecordActivityResDto.of(hobby, recorded.activityRecord(), recorded.activity(), reqDto.getSticker(), isCheckStickerFull(hobby));
    }

    @Transactional(readOnly = true)
    public GetRecentActivityListResDto getRecentActivityList(Long hobbyId, CustomUserDetails user) {
        User currentUser = userUtil.getCurrentUser(user);
        log.info("[ActivityService] 최근 활동 목록 조회 - hobbyId={}, userId={}", hobbyId, currentUser.getId());
        return activityRepository.getRecentActivityList(hobbyId, currentUser.getId());
    }

    @Transactional
    public MessageResDto updateActivity(Long activityId, UpdateActivityReqDto reqDto, CustomUserDetails user) {
        log.info("[ActivityService] 활동 수정 요청 - activityId={}, content={}", activityId, reqDto.getContent());
        User currentUser = userUtil.getCurrentUser(user);
        Activity activity = activityUtil.getActivityByUserId(activityId, currentUser.getId());

        Hobby hobby = activity.getHobby();
        hobby.validateInProgress();

        String beforeContent = activity.getContent();
        activity.updateContent(reqDto.getContent());

        log.info("[ActivityService] 활동 수정 완료 - activityId={}, userId={}, before='{}', after='{}'", activityId, currentUser.getId(), beforeContent, reqDto.getContent());
        activityCacheService.evictCacheAfterCommit(currentUser.getId(), hobby.getId());
        return new MessageResDto(ActivitySuccessCode.ACTIVITY_UPDATE_SUCCESS.getMessage());
    }

    @Transactional
    public MessageResDto deleteActivity(Long activityId, CustomUserDetails user) {
        log.info("[ActivityService] 활동 삭제 요청 - activityId={}", activityId);
        User currentUser = userUtil.getCurrentUser(user);
        Activity activity = activityUtil.getActivityByUserId(activityId, currentUser.getId());

        activity.validateDeletable();
        Hobby hobby = activity.getHobby();
        hobby.validateInProgress();
        activityRepository.delete(activity);

        log.info("[ActivityService] 활동 삭제 완료 - activityId={}, userId={}", activityId, currentUser.getId());
        activityCacheService.evictCacheAfterCommit(currentUser.getId(), hobby.getId());
        return new MessageResDto(ActivitySuccessCode.ACTIVITY_DELETE_SUCCESS.getMessage());
    }

    @Transactional
    public CollectActivityResDto collectActivity(Long hobbyId, Long activityId, CustomUserDetails user) {
        User currentUser = userUtil.getCurrentUser(user);
        log.info("[Activity Collect] 시작 - 사용자: {}, 취미ID: {}, 활동ID: {}", currentUser.getId(), hobbyId, activityId);

        Hobby hobby = hobbyUtil.getHobbyByUserId(hobbyId, currentUser);

        ActivityRecordCollectInfo originActivity = activityRepository.getCollectActivityInfo(activityId)
                .orElseThrow(() -> {
                    log.warn("[Activity Collect] 실패 - 원본 활동을 찾을 수 없음. 활동ID: {}", activityId);
                    return new CustomException(ErrorCode.ACTIVITY_NOT_FOUND);
                });

        hobby.validateInProgress();
        validateTargetUser(currentUser.getId(), originActivity);
        log.info("[Activity Collect] 검증 완료 - 활동 소유자ID: {}", originActivity.getUserId());

        Activity newActivity = activityRepository.save(Activity.createActivity(currentUser, hobby, originActivity.getContent(), false));

        log.info("[Activity Collect] 완료 - 생성된 활동ID: {}, 저장된 취미: {}", newActivity.getId(), hobby.getHobbyName());
        return CollectActivityResDto.of(hobby, newActivity);
    }

    @Transactional
    public AddActivityResDto addActivity(Long hobbyId, AddActivityReqDto reqDto, CustomUserDetails user) {
        Hobby hobby = hobbyUtil.getHobby(hobbyId);
        User currentUser = userUtil.getCurrentUser(user);
        hobbyUtil.verifyHobbyOwner(hobby, currentUser);
        hobby.validateInProgress();

        log.info("[AddActivity] 시작 - UserId: {}, HobbyId: {}, 요청 활동 수: {}", currentUser.getId(), hobbyId, reqDto.getActivities().size());

        List<Activity> activities = reqDto.getActivities().stream()
                .map(activity -> Activity.createActivity(currentUser, hobby, activity.getContent(), activity.isAiRecommended()))
                .toList();

        activityBulkRepository.bulkInsertActivities(activities);
        log.info("[AddActivity] 성공 - 저장된 활동 수: {}", activities.size());
        activityCacheService.evictCacheAfterCommit(currentUser.getId(), hobby.getId());

        return AddActivityResDto.of(activities.size());
    }
    /**
     * 기록은 이미 커밋된 뒤다. 카드를 못 만들어도 기록을 되돌릴 수 없고(되돌리면 같은 날 다시 기록하는 순간
     * 스티커가 이중으로 쌓인다), 응답을 실패로 내리면 클라이언트가 "기록 실패"로 오해해 재시도하다
     * {@code STICKER_COMPLETION_REACHED}를 받는다. 그래서 예외를 삼키고 로그만 남긴다.
     * LLM 실패는 {@link HobbyCardService}가 기본 문구 카드로 흡수하므로 여기까지 오는 것은 DB·S3 같은 그 외 실패다.
     */
    private void createHobbyCard(Hobby hobby, User currentUser) {
        log.info("[HobbyCard] 생성 프로세스 시작 - 사용자: {}, 취미: {}", currentUser.getId(), hobby.getId());

        try {
            hobbyCardService.createHobbyCard(currentUser, hobby);
            currentUser.obtainHobbyCard();
        } catch (Exception e) {
            log.error("[HobbyCard][ERROR] 기록은 커밋됐으나 취미 카드 생성에 실패 - 사용자: {}, 취미: {}, 원인: {}",
                    currentUser.getId(), hobby.getId(), e.getMessage(), e);
        }
    }

    static boolean isCheckStickerFull(Hobby hobby) {
        if (hobby.getCurrentStickerNum() == null || hobby.getGoalDays() == null) {
            return false;
        }
        return Objects.equals(hobby.getCurrentStickerNum().intValue(), STICKER_COMPLETE_COUNT)
                && Objects.equals(hobby.getGoalDays().intValue(), STICKER_COMPLETE_COUNT);
    }

    private void validateTargetUser(String currentUserId, ActivityRecordCollectInfo target) {
        if (target.isUserDeleted()) {
            throw new CustomException(ErrorCode.ACTIVITY_RECORD_NOT_FOUND);
        }

        // 차단 관계 확인 (양방향)
        boolean isBlocked = friendRelationRepository.existsByFriendship(currentUserId, target.getUserId(), FriendRelationStatus.BLOCK)
                || friendRelationRepository.existsByFriendship(target.getUserId(), currentUserId, FriendRelationStatus.BLOCK);

        if (isBlocked) {
            throw new CustomException(ErrorCode.ACTIVITY_NOT_FOUND);
        }
    }
}
