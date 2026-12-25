package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.activity.dto.response.FastAPIHobbyCardResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.entity.HobbyCard;
import com.example.ForDay.domain.hobby.repository.HobbyCardRepository;
import com.example.ForDay.domain.record.entity.ActivityRecord;
import com.example.ForDay.domain.record.repository.ActivityRecordRepository;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.ai.annotation.CallsLlm;
import com.example.ForDay.global.ai.service.AiHobbyCardService;
import com.example.ForDay.global.port.ImageUrlPort;
import com.example.ForDay.global.port.ImageLifecyclePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import static com.example.ForDay.global.common.constants.FileStorageConstants.TEMP_COVER_PATH;
import static com.example.ForDay.global.common.constants.FileStorageConstants.TEMP_HOBBY_CARD_PATH;

@Service
@RequiredArgsConstructor
@Slf4j
public class HobbyCardService {

    private static final String DEFAULT_HOBBY_IMAGE_URL = "https://your-bucket.s3.../default-hobby-image.png";

    private final ActivityRecordRepository activityRecordRepository;
    private final HobbyCardRepository hobbyCardRepository;
    private final ImageUrlPort imageUrlPort;
    private final ImageLifecyclePort imageLifecyclePort;
    private final AiHobbyCardService aiHobbyCardService;

    /**
     * 트랜잭션 밖에서 부른다(LLM 호출이 있다, {@link CallsLlm}). 기록은 이미 커밋된 뒤라 카드를 못 만들면
     * 되돌릴 방법이 없으므로, 문구 생성(LLM)이 실패하면 기본 문구로 카드를 만든다. 카드 목록을 내려주는
     * 응답 계약은 그대로다 - "카드가 아직 없는" 상태를 새로 만들지 않는다.
     */
    @CallsLlm
    public HobbyCard createHobbyCard(User user, Hobby hobby) {
        String content = resolveContent(hobby);
        String hobbyCardImageUrl = resolveHobbyCardImageUrl(hobby);

        HobbyCard hobbyCard = HobbyCard.of(user, hobby, content, hobbyCardImageUrl);
        hobbyCardRepository.save(hobbyCard);

        log.info("[HobbyCard] 생성 완료 - 카드ID: {}, 사용자: {}", hobbyCard.getId(), user.getId());
        return hobbyCard;
    }

    private String resolveContent(Hobby hobby) {
        try {
            FastAPIHobbyCardResDto response = aiHobbyCardService.requestHobbyCardContentAI(hobby);
            return response.getContent();
        } catch (Exception e) {
            log.warn("[HobbyCard] AI 문구 생성 실패 - 기본 문구로 카드를 만든다. hobbyId: {}, 원인: {}", hobby.getId(), e.getMessage());
            return AiHobbyCardService.DEFAULT_CONTENT;
        }
    }

    private String resolveHobbyCardImageUrl(Hobby hobby) {
        String coverImageUrl = resolveCoverImageUrl(hobby);
        if (!StringUtils.hasText(coverImageUrl)) {
            return null;
        }

        try {
            String coverImageKey = imageUrlPort.extractKeyFromFileUrl(coverImageUrl);
            String hobbyCardImageKey = coverImageKey.replace(TEMP_COVER_PATH, TEMP_HOBBY_CARD_PATH);
            imageLifecyclePort.copy(coverImageKey, hobbyCardImageKey);

            String hobbyCardImageUrl = imageUrlPort.createFileUrl(hobbyCardImageKey);
            log.info("[HobbyCard] S3 이미지 복사 완료 - {} -> {}", coverImageKey, hobbyCardImageKey);
            return hobbyCardImageUrl;

        } catch (Exception e) {
            log.warn("[HobbyCard] S3 이미지 처리 중 오류 발생 (프로세스는 계속됨) - {}", e.getMessage());
            return null;
        }
    }

    private String resolveCoverImageUrl(Hobby hobby) {
        if (hobby.getCoverImageUrl() != null) {
            return hobby.getCoverImageUrl();
        }
        return activityRecordRepository.findLatestImageRecord(hobby.getId())
                .map(ActivityRecord::getImageUrl)
                .orElse(DEFAULT_HOBBY_IMAGE_URL);
    }
}