package com.example.ForDay.domain.activity.service;

import com.example.ForDay.domain.activity.dto.response.GetAiRecommendItemsResDto;
import com.example.ForDay.domain.activity.entity.ActivityRecommendItem;
import com.example.ForDay.domain.activity.repository.ActivityRecommendItemRepository;
import com.example.ForDay.domain.activity.type.AIItemType;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.service.HobbyAiSummaryService;
import com.example.ForDay.domain.hobby.utils.HobbyUtil;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.common.constants.AiMessageConstants;
import com.example.ForDay.global.oauth.CustomUserDetails;
import com.example.ForDay.global.util.UserUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityRecommendItemService {
    private final UserUtil userUtil;
    private final HobbyUtil hobbyUtil;
    private final ActivityRecommendItemRepository recommendItemRepository;
    private final HobbyAiSummaryService hobbyAiSummaryService;

    /**
     * 트랜잭션을 걸지 않는다. 요약({@code determine})이 캐시 미스일 때 LLM을 부르므로 메서드 전체를 읽기
     * 트랜잭션으로 묶으면 응답을 기다리는 내내 커넥션을 쥔다(#429). 조회 두 번은 각 리포지토리 호출의
     * 짧은 트랜잭션에서 끝나고, 응답 조립은 일반 필드만 읽으므로 지연 로딩이 필요 없다.
     */
    public GetAiRecommendItemsResDto getAiRecommendItems(Long hobbyId, CustomUserDetails user, AIItemType type) {
        User currentUser = userUtil.getCurrentUser(user);
        log.info("[AI Recommend] 아이템 조회 시작 - HobbyId: {}, Type: {}", hobbyId, type);

        Hobby hobby = hobbyUtil.getHobbyByUserId(hobbyId, currentUser);
        List<ActivityRecommendItem> items = recommendItemRepository.findAllByHobbyIdAndDate(hobby.getId(), LocalDate.now().atStartOfDay(), LocalDate.now().atTime(LocalTime.MAX), type);

        if (items.isEmpty()) {
            return new GetAiRecommendItemsResDto();
        }
        String userSummaryText = AiMessageConstants.formatPreviousRecommendation(hobbyAiSummaryService.determine(currentUser, hobby));

        return GetAiRecommendItemsResDto.of(hobby, items, userSummaryText);
    }
}
