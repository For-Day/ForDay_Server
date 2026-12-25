package com.example.ForDay.global.measure.adapter;

import com.example.ForDay.global.measure.MeasureAiSettings;
import com.example.ForDay.global.port.ImageLifecyclePort;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 측정용 이미지 저장소. {@code --measure.ai.fake-s3=true}일 때만 실제 S3 어댑터를 대체한다(#429).
 *
 * <p>완주 기록 경로는 취미 카드를 만들면서 트랜잭션 안에서 S3 copy를 호출한다
 * ({@code HobbyCardService#resolveHobbyCardImageUrl}). 로컬에는 AWS 자격증명이 없어서
 * {@code MeasureS3Config}의 인스턴스 프로파일 자격증명이 메타데이터 엔드포인트를 두드리다
 * 실패하는데, 그 시간이 요청마다 끼면 <b>LLM 지연이 아니라 자격증명 조회가 측정 대상</b>이 된다.
 *
 * <p>그래서 이 실험에서는 S3를 지연만 흉내 낸다. 기본 지연은 0이다 - 실제 S3 copy 지연은 측정한
 * 적이 없으므로 임의의 숫자를 넣지 않고, LLM을 유일한 변수로 둔다. 지연을 주려면
 * {@code POST /measure/ai/config?s3CopyLatencyMs=}로 정하고 결과에 가정값임을 적는다.
 *
 * <p>기본값이 꺼짐인 이유: 이미지 리사이즈 측정(AWS 측정 환경)은 실제 S3를 쓴다. 프로파일만으로
 * 켜면 그 측정까지 가짜 S3가 가로챈다.
 */
@Component
@Primary
@Profile("measure")
@ConditionalOnProperty(name = "measure.ai.fake-s3", havingValue = "true")
@RequiredArgsConstructor
public class MeasuringImageLifecycleAdapter implements ImageLifecyclePort {

    private final MeasureAiSettings settings;

    @Override
    public void validateExists(String imageUrl) {
        // 측정 요청은 imageUrl을 보내지 않는다.
    }

    @Override
    public void copy(String sourceKey, String destinationKey) {
        long millis = settings.s3CopyLatencyMs();
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void deleteAfterCommit(String imageUrl) {
        // 측정 대상 아님
    }

    @Override
    public void deleteOrphanCopy(String key) {
        // 측정 대상 아님
    }
}
