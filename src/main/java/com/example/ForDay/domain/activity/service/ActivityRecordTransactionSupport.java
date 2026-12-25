package com.example.ForDay.domain.activity.service;

import com.example.ForDay.domain.activity.entity.Activity;
import com.example.ForDay.domain.activity.repository.ActivityRepository;
import com.example.ForDay.domain.hobby.dto.request.RecordActivityReqDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.record.command.RecordCreateCommand;
import com.example.ForDay.domain.record.entity.ActivityRecord;
import com.example.ForDay.domain.record.repository.ActivityRecordRepository;
import com.example.ForDay.domain.record.service.TodayRecordRedisService;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.common.error.exception.CustomException;
import com.example.ForDay.global.common.error.exception.ErrorCode;
import com.example.ForDay.global.port.ImageLifecyclePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/**
 * 활동 기록 저장을 짧은 쓰기 트랜잭션으로 끝낸다(#429 2단계).
 *
 * <p>스티커 66개를 채운 기록은 취미 카드(LLM)를 만든다. 예전에는 기록 저장과 카드 생성이 한 트랜잭션이라
 * LLM 응답을 기다리는 내내 DB 커넥션을 쥐었고, LLM이 실패하면 방금 쓴 기록까지 롤백됐다.
 * 이제 {@link ActivityService}가 이 빈으로 기록을 먼저 커밋한 뒤, 트랜잭션 밖에서 카드를 만든다.
 *
 * <p>같은 클래스 안에서 부르면 프록시를 타지 않아 트랜잭션이 안 걸리므로 별도 빈으로 둔다
 * ({@code HobbyCoverTransactionSupport}와 같은 이유).
 *
 * <p>반환하는 엔티티는 트랜잭션이 끝나면 분리(detach)된다. 호출한 쪽은 응답 조립과 카드 생성에 필요한
 * 일반 필드만 읽는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class ActivityRecordTransactionSupport {

    private static final int STICKER_COMPLETE_COUNT = 66;

    private final ActivityRepository activityRepository;
    private final ActivityRecordRepository activityRecordRepository;
    private final TodayRecordRedisService todayRecordRedisService;
    private final ImageLifecyclePort imageLifecyclePort;

    /** 기록 저장 결과. {@code stickerFull}이면 호출한 쪽이 이어서 취미 카드를 만든다. */
    record RecordedActivity(Hobby hobby, ActivityRecord activityRecord, Activity activity, boolean stickerFull) {
    }

    /**
     * 기록을 저장하고 커밋한다. "오늘 기록함" 표시는 커밋 직후 반영된다(트랜잭션 동기화).
     * 카드 생성이 이어서 실패해도 이 기록은 남으므로, 같은 날 다시 기록해 스티커가 이중으로 쌓이지 않는다.
     */
    @Transactional
    public RecordedActivity record(Long activityId, RecordActivityReqDto reqDto, User currentUser) {
        Activity activity = activityRepository.findByIdAndUserIdWithHobby(activityId, currentUser.getId())
                .orElseThrow(() -> new CustomException(ErrorCode.ACTIVITY_NOT_FOUND));
        Hobby hobby = activity.getHobby();

        hobby.validateCanRecord();
        todayRecordRedisService.validateNotRecordedToday(currentUser.getId(), hobby.getId());
        imageLifecyclePort.validateExists(reqDto.getImageUrl());

        ActivityRecord activityRecord = ActivityRecord.of(hobby, activity, currentUser, toCreateCommand(reqDto));
        activity.record();
        currentUser.obtainSticker();
        activityRecordRepository.save(activityRecord);

        log.info("[RecordActivity] 기록 저장 성공 - RecordId: {}, 현재 스티커 수: {}", activityRecord.getId(), hobby.getCurrentStickerNum());

        todayRecordRedisService.markAsRecorded(currentUser.getId(), hobby.getId());
        return new RecordedActivity(hobby, activityRecord, activity, hobby.isStickerFull());
    }

    /** {@link #record}의 테스트용 변형. 오늘 기록 제한이 없고, 완주 여부는 스티커 수로만 본다. */
    @Transactional
    public RecordedActivity testRecord(Long activityId, RecordActivityReqDto reqDto, User currentUser) {
        Activity activity = activityRepository.findByIdAndUserIdWithHobby(activityId, currentUser.getId())
                .orElseThrow(() -> new CustomException(ErrorCode.ACTIVITY_NOT_FOUND));
        Hobby hobby = activity.getHobby();

        if (ActivityService.isCheckStickerFull(hobby)) throw new CustomException(ErrorCode.STICKER_COMPLETION_REACHED);
        hobby.validateInProgress();
        imageLifecyclePort.validateExists(reqDto.getImageUrl());

        ActivityRecord activityRecord = ActivityRecord.of(hobby, activity, currentUser, toCreateCommand(reqDto));

        activity.record();
        currentUser.obtainSticker();
        activityRecordRepository.save(activityRecord);

        boolean stickerFull = Objects.equals(hobby.getCurrentStickerNum(), STICKER_COMPLETE_COUNT);
        return new RecordedActivity(hobby, activityRecord, activity, stickerFull);
    }

    private RecordCreateCommand toCreateCommand(RecordActivityReqDto reqDto) {
        return new RecordCreateCommand(
                reqDto.getSticker(),
                reqDto.getMemo(),
                reqDto.getVisibility(),
                reqDto.getImageUrl()
        );
    }
}
