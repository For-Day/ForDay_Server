package com.example.ForDay.domain.hobby.service;

import com.example.ForDay.domain.hobby.dto.AiInsightResult;
import com.example.ForDay.domain.hobby.entity.Hobby;
import com.example.ForDay.domain.user.entity.User;
import com.example.ForDay.global.ai.annotation.CallsLlm;
import com.example.ForDay.global.ai.service.AiCallCountService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class HobbyAiInsightService {

    private final AiCallCountService aiCallCountService;
    private final HobbyAiSummaryService hobbyAiSummaryService;

    @Value("${ai.max-call-limit}")
    private int maxCallLimit;

    /** 요약 캐시 미스 시 LLM을 호출한다. {@code @Transactional} 밖에서 부른다({@link CallsLlm}). */
    @CallsLlm
    public AiInsightResult resolveInsight(User user, Hobby hobby) {
        int currentCount = aiCallCountService.getCurrentCount(user.getSocialId(), hobby.getId());
        int remaining = maxCallLimit - currentCount;
        boolean isCallRemaining = remaining > 0;

        String summaryText = hobbyAiSummaryService.determine(user, hobby);

        return new AiInsightResult(summaryText, isCallRemaining, remaining);
    }
}