package com.example.ForDay.domain.hobby.dto;

import com.example.ForDay.domain.hobby.dto.response.GetHomeHobbyInfoResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;

/**
 * 홈 화면에 필요한 DB 조회 결과. 트랜잭션 안에서 한 번에 읽어 두고 커넥션을 반납한 뒤,
 * 트랜잭션 밖에서 AI 요약을 붙이는 데 쓴다.
 *
 * <p>{@code targetHobby}나 {@code response}가 없으면 기본 응답을 내려야 하므로 {@link #isEmpty()}로 가른다.
 */
public record HomeHobbySnapshot(
        Hobby targetHobby,
        GetHomeHobbyInfoResDto response,
        boolean hasUnreadNotification
) {
    public static HomeHobbySnapshot empty() {
        return new HomeHobbySnapshot(null, null, false);
    }

    public boolean isEmpty() {
        return targetHobby == null || response == null;
    }
}
