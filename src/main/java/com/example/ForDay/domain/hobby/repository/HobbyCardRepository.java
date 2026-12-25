package com.example.ForDay.domain.hobby.repository;

import com.example.ForDay.domain.hobby.entity.HobbyCard;
import org.springframework.data.jpa.repository.JpaRepository;

public interface HobbyCardRepository extends JpaRepository<HobbyCard, Long>, HobbyCardRepositoryCustom {

    /** 사용자가 지금까지 만든 취미 카드 수. 카드는 삭제하지 않으므로 누적 수와 같다. {@code hobby_cards.user_id}에 인덱스가 있다. */
    long countByUserId(String userId);
}
