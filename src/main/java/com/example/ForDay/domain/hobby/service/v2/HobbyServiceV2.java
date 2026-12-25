package com.example.ForDay.domain.hobby.service.v2;

import com.example.ForDay.domain.hobby.dto.AiInsightResult;
import com.example.ForDay.domain.hobby.dto.HomeHobbySnapshot;
import com.example.ForDay.domain.hobby.dto.request.HobbyCreateReqDtoV2;
import com.example.ForDay.domain.hobby.dto.request.UpdateMyHobbySettingReqDtoV2;
import com.example.ForDay.domain.hobby.dto.response.GetHomeHobbyInfoResDto;
import com.example.ForDay.domain.hobby.dto.response.HobbyCreateResDtoV2;
import com.example.ForDay.domain.hobby.dto.response.MyHobbySettingResDtoV2;
import com.example.ForDay.domain.hobby.dto.response.UpdateMyHobbySettingResDtoV2;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.repository.HobbyRepository;
import com.example.ForDay.domain.hobby.service.HobbyAiInsightService;
import com.example.ForDay.domain.hobby.service.HobbyHomeTransactionSupport;
import com.example.ForDay.domain.hobby.type.HobbyStatus;
import com.example.ForDay.domain.hobby.validator.HobbyValidator;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.domain.user.repository.UserRepository;
import com.example.ForDay.global.common.error.exception.CustomException;
import com.example.ForDay.global.common.error.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HobbyServiceV2 {
    private final HobbyRepository hobbyRepository;
    private final HobbyValidator hobbyValidator;
    private final HobbyHomeTransactionSupport hobbyHomeTransactionSupport;
    private final HobbyAiInsightService hobbyAiInsightService;
    private final UserRepository userRepository;

    @Transactional
    public HobbyCreateResDtoV2 hobbyCreate(HobbyCreateReqDtoV2 reqDto, User currentUser) {
        log.info("[HobbyCreate] Start - userId={}, hobbyCount={}", currentUser.getId(), reqDto.getHobbyList().size());

        hobbyValidator.validateMaxInProgressHobbiesV2(currentUser, reqDto.getHobbyList().size());
        hobbyValidator.validateDuplicateHobbyV2(reqDto.getHobbyList(), currentUser);

        int nextStartSeq = getNextStartSequence(currentUser);

        List<Hobby> hobbies = new ArrayList<>();
        for (int i = 0; i < reqDto.getHobbyList().size(); i++) {
            HobbyCreateReqDtoV2.HobbyInfo info = reqDto.getHobbyList().get(i);
            hobbies.add(Hobby.createNewHobbyV2(
                    currentUser, info.getHobbyInfoId(), info.getHobbyName(), nextStartSeq + i));
        }

        List<Hobby> savedHobbies = hobbyRepository.saveAll(hobbies);

        if (!currentUser.isOnboardingCompleted()) {
            currentUser.completeOnboarding();
            log.info("[HobbyCreate] User onboarding marked as completed: userId={}", currentUser.getId());
            userRepository.save(currentUser);
        }

        return HobbyCreateResDtoV2.from(savedHobbies);
    }

    @Transactional(readOnly = true)
    public MyHobbySettingResDtoV2 myHobbySetting(User currentUser) {
        List<Hobby> allHobbies = hobbyRepository.findAllByUser(currentUser);

        List<Hobby> progressHobbies = allHobbies.stream()
                .filter(h -> h.getStatus() == HobbyStatus.IN_PROGRESS)
                .sorted(Comparator.comparing(Hobby::getSequence, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();

        boolean isProgressDeletable = progressHobbies.size() > 1;

        List<MyHobbySettingResDtoV2.ProgressHobbyList> progressList = progressHobbies.stream()
                .map(h -> MyHobbySettingResDtoV2.ProgressHobbyList.from(h, isProgressDeletable))
                .toList();

        List<MyHobbySettingResDtoV2.HiddenHobbyList> hiddenList = allHobbies.stream()
                .filter(h -> h.getStatus() == HobbyStatus.ARCHIVED)
                .sorted(Comparator.comparing(Hobby::getCreatedAt).reversed())
                .map(MyHobbySettingResDtoV2.HiddenHobbyList::from)
                .toList();

        return new MyHobbySettingResDtoV2(progressList, hiddenList);
    }

    @Transactional
    public UpdateMyHobbySettingResDtoV2 updateMyHobbySetting(UpdateMyHobbySettingReqDtoV2 reqDto, User currentUser) {
        List<Hobby> userHobbies = hobbyRepository.findAllByUser(currentUser);
        Map<Long, Hobby> hobbyMap = userHobbies.stream().collect(Collectors.toMap(Hobby::getId, h -> h));

        hobbyValidator.validateDuplicateSequence(reqDto.getProgressHobbyList());
        for (UpdateMyHobbySettingReqDtoV2.ProgressUpdateInfo info : reqDto.getProgressHobbyList()) {
            Hobby hobby = hobbyMap.get(info.getHobbyId());
            if (hobby == null) throw new CustomException(ErrorCode.HOBBY_NOT_FOUND);

            hobby.updateStatusAndSequence(info.getSequence(), HobbyStatus.IN_PROGRESS);
        }

        if (reqDto.getHiddenHobbyList() != null) {
            hobbyValidator.validateDuplicateSequence(reqDto.getHiddenHobbyList());
            for (UpdateMyHobbySettingReqDtoV2.HiddenUpdateInfo info : reqDto.getHiddenHobbyList()) {
                Hobby hobby = hobbyMap.get(info.getHobbyId());
                if (hobby == null) throw new CustomException(ErrorCode.HOBBY_NOT_FOUND);

                hobby.updateStatusAndSequence(info.getSequence(), HobbyStatus.ARCHIVED);
            }
        }

        return UpdateMyHobbySettingResDtoV2.from(userHobbies);
    }

    /**
     * 트랜잭션을 걸지 않는다. DB 조회는 {@link HobbyHomeTransactionSupport}의 짧은 읽기 트랜잭션에서 끝내고,
     * 캐시 미스 시 수 초가 걸리는 AI 요약은 커넥션을 쥐지 않은 채 기다린다(#429).
     */
    public GetHomeHobbyInfoResDto getHomeHobbyInfo(Long hobbyId, User currentUser) {
        log.info("[GetHomeHobbyInfoV2] Dashboard inquiry - UserId: {}, TargetHobbyId: {}", currentUser.getId(), hobbyId == null ? "DEFAULT(Latest)" : hobbyId);

        HomeHobbySnapshot snapshot = hobbyHomeTransactionSupport.loadV2(hobbyId, currentUser);
        if (snapshot.isEmpty()) {
            return GetHomeHobbyInfoResDto.ofDefault(currentUser.getNickname());
        }

        Hobby targetHobby = snapshot.targetHobby();
        AiInsightResult aiInsight = hobbyAiInsightService.resolveInsight(currentUser, targetHobby);
        log.info("[GetHomeHobbyInfoV2] Completion - UserId: {}, Hobby: {}, AI Success: {}", currentUser.getId(), targetHobby.getHobbyName(), !aiInsight.summaryText().isEmpty());

        return GetHomeHobbyInfoResDto.of(snapshot.hasUnreadNotification(), snapshot.response(), currentUser.getNickname(), aiInsight);
    }

    private int getNextStartSequence(User user) {
        Integer maxSeq = hobbyRepository.findMaxSequenceByUserAndStatus(user, HobbyStatus.IN_PROGRESS);
        return (maxSeq == null) ? 1 : maxSeq + 1;
    }
}
