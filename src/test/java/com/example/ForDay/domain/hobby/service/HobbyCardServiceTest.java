package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.activity.dto.response.FastAPIHobbyCardResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.entity.HobbyCard;
import com.example.ForDay.domain.hobby.repository.HobbyCardRepository;
import com.example.ForDay.domain.record.repository.ActivityRecordRepository;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.ai.service.AiHobbyCardService;
import com.example.ForDay.global.common.error.exception.CustomException;
import com.example.ForDay.global.common.error.exception.ErrorCode;
import com.example.ForDay.global.port.ImageLifecyclePort;
import com.example.ForDay.global.port.ImageUrlPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #429 2단계 - 기록이 이미 커밋된 뒤에 만드는 카드라, 문구 생성(LLM)이 실패해도 카드는 만들어야 한다.
 * 카드를 못 만들면 되돌릴 방법도, 다시 만들 경로도 없다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HobbyCardServiceTest {

    @Mock private ActivityRecordRepository activityRecordRepository;
    @Mock private HobbyCardRepository hobbyCardRepository;
    @Mock private ImageUrlPort imageUrlPort;
    @Mock private ImageLifecyclePort imageLifecyclePort;
    @Mock private AiHobbyCardService aiHobbyCardService;
    @Mock private User user;
    @Mock private Hobby hobby;

    @InjectMocks private HobbyCardService sut;

    @BeforeEach
    void setUp() {
        when(user.getId()).thenReturn("user-1");
        when(hobby.getId()).thenReturn(10L);
        // 커버 이미지가 없고 기록 이미지도 없는 취미 - S3 처리는 이 테스트의 관심사가 아니다
        when(hobby.getCoverImageUrl()).thenReturn(null);
    }

    private HobbyCard savedCard() {
        ArgumentCaptor<HobbyCard> captor = ArgumentCaptor.forClass(HobbyCard.class);
        verify(hobbyCardRepository).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("LLM이 문구를 만들면 그 문구로 카드를 만든다")
    void LLM_성공() {
        when(aiHobbyCardService.requestHobbyCardContentAI(hobby))
                .thenReturn(new FastAPIHobbyCardResDto("매일 달리며 단단해졌어요"));

        sut.createHobbyCard(user, hobby);

        assertThat(savedCard().getContent()).isEqualTo("매일 달리며 단단해졌어요");
    }

    @Test
    @DisplayName("LLM이 실패하면 기본 문구로 카드를 만든다 - 카드가 영영 사라지지 않는다")
    void LLM_실패시_기본_문구() {
        when(aiHobbyCardService.requestHobbyCardContentAI(hobby))
                .thenThrow(new CustomException(ErrorCode.AI_RESPONSE_INVALID));

        sut.createHobbyCard(user, hobby);

        assertThat(savedCard().getContent()).isEqualTo(AiHobbyCardService.DEFAULT_CONTENT);
    }

    @Test
    @DisplayName("LLM 호출 자체가 예외(타임아웃 등)를 내도 기본 문구로 카드를 만든다")
    void LLM_예외시_기본_문구() {
        when(aiHobbyCardService.requestHobbyCardContentAI(any())).thenThrow(new IllegalStateException("timeout"));

        sut.createHobbyCard(user, hobby);

        assertThat(savedCard().getContent()).isEqualTo(AiHobbyCardService.DEFAULT_CONTENT);
    }
}
