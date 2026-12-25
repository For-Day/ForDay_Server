package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.hobby.dto.HomeHobbySnapshot;
import com.example.ForDay.domain.hobby.dto.response.GetHomeHobbyInfoResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.repository.HobbyRepository;
import com.example.ForDay.domain.hobby.utils.HobbyUtil;
import com.example.ForDay.domain.notification.service.NotificationService;
import com.example.ForDay.domain.user.entity.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 홈 화면의 DB 조회만 짧은 읽기 트랜잭션으로 묶는다(#429 2단계).
 *
 * <p>홈 응답은 DB 조회 뒤에 AI 요약(LLM, 캐시 미스 시 수 초)을 붙인다. 이 둘이 한 트랜잭션에 있으면
 * 요약을 기다리는 내내 DB 커넥션을 쥔다. 그래서 조회는 여기서 끝내고 커넥션을 반납한 뒤, 호출한 쪽이
 * 트랜잭션 밖에서 {@code HobbyAiInsightService#resolveInsight}를 부른다.
 *
 * <p>같은 클래스 안에서 부르면 프록시를 타지 않아 트랜잭션이 안 걸리므로, {@code HobbyCoverTransactionSupport}처럼
 * 별도 빈으로 둔다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HobbyHomeTransactionSupport {

    private final HobbyRepository hobbyRepository;
    private final HobbyUtil hobbyUtil;
    private final NotificationService notificationService;

    /** v1: 가장 최근에 시작한 진행 중 취미를 기본 대상으로 한다. */
    @Transactional(readOnly = true)
    public HomeHobbySnapshot loadV1(Long hobbyId, User currentUser) {
        Hobby targetHobby = (hobbyId != null) ? hobbyUtil.getHobby(hobbyId) : hobbyUtil.getLatestInProgressHobby(currentUser);
        if (targetHobby == null) {
            return HomeHobbySnapshot.empty();
        }

        GetHomeHobbyInfoResDto response = hobbyRepository.getHomeHobbyInfo(targetHobby.getId(), currentUser);
        if (response == null) {
            log.warn("[GetHomeHobbyInfo] Failed to fetch hobby data - HobbyId: {}", targetHobby.getId());
            return HomeHobbySnapshot.empty();
        }
        return new HomeHobbySnapshot(targetHobby, response, notificationService.unreadNotificationExists(currentUser));
    }

    /** v2: 순서(sequence)가 가장 앞선 진행 중 취미를 기본 대상으로 한다. */
    @Transactional(readOnly = true)
    public HomeHobbySnapshot loadV2(Long hobbyId, User currentUser) {
        Hobby targetHobby = (hobbyId != null) ? hobbyUtil.getHobby(hobbyId) : hobbyUtil.getFirstHobby(currentUser);
        if (targetHobby == null) {
            return HomeHobbySnapshot.empty();
        }

        GetHomeHobbyInfoResDto response = hobbyRepository.getHomeHobbyInfoV2(targetHobby.getId(), currentUser);
        if (response == null) {
            log.warn("[GetHomeHobbyInfoV2] Failed to fetch hobby data - HobbyId: {}", targetHobby.getId());
            return HomeHobbySnapshot.empty();
        }
        return new HomeHobbySnapshot(targetHobby, response, notificationService.unreadNotificationExists(currentUser));
    }
}
