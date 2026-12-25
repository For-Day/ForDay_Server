package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.activity.entity.ActivityRecommendItem;
import com.example.ForDay.domain.activity.repository.ActivityRecommendItemRepository;
import com.example.ForDay.domain.hobby.dto.response.FastAPIRecommendResDto;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.hobby.repository.HobbyRepository;
import com.example.ForDay.domain.hobby.validator.HobbyValidator;
import com.example.ForDay.domain.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * AI 활동 추천의 앞뒤 DB 작업(Tx1: 접근 검증, Tx2: 추천 항목 저장)을 각각 짧은 트랜잭션으로 묶는다(#429 2단계).
 *
 * <p>추천 한 번에 LLM을 두 번까지 부른다(추천 생성 + 활동 요약). 이 호출들이 트랜잭션 안에 있으면
 * 응답을 기다리는 내내 DB 커넥션을 쥔다. 그래서 호출하는 쪽({@code HobbyService#activityAiRecommend})은
 * 트랜잭션 없이 Tx1 → (LLM) → Tx2 순서로 부른다. 같은 클래스 안에서 부르면 프록시를 타지 않아
 * 트랜잭션이 안 걸리므로 별도 빈으로 둔다({@code HobbyCoverTransactionSupport}와 같은 이유).
 */
@Component
@RequiredArgsConstructor
public class ActivityRecommendTransactionSupport {

    private final HobbyValidator hobbyValidator;
    private final HobbyRepository hobbyRepository;
    private final ActivityRecommendItemRepository activityRecommendItemRepository;

    /** Tx1 (readOnly): 소유자·진행 상태를 검증하고 커넥션을 바로 반납한다. */
    @Transactional(readOnly = true)
    public Hobby validateAccess(Long hobbyId, User currentUser) {
        return hobbyValidator.validateHobbyAccess(hobbyId, currentUser);
    }

    /**
     * Tx2 (write): LLM 응답을 받은 뒤에만 부른다. Tx1에서 읽은 {@code Hobby}는 이미 분리(detach)되었으므로
     * 식별자만으로 참조를 만들어 연결한다.
     */
    @Transactional
    public void saveItems(Long hobbyId, FastAPIRecommendResDto response) {
        Hobby hobby = hobbyRepository.getReferenceById(hobbyId);
        List<ActivityRecommendItem> items = response.getActivities().stream()
                .map(item -> ActivityRecommendItem.builder()
                        .hobby(hobby)
                        .content(item.getContent())
                        .description(item.getDescription())
                        .build())
                .toList();

        activityRecommendItemRepository.saveAll(items);
    }
}
