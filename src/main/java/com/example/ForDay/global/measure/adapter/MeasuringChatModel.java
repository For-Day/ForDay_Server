package com.example.ForDay.global.measure.adapter;

import com.example.ForDay.global.measure.MeasureAiRecorder;
import com.example.ForDay.global.measure.MeasureAiSettings;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 측정용 LLM. {@code measure} 프로파일에서 OpenAI 모델을 대체한다(#429).
 *
 * <p>실제 OpenAI를 쓰지 않는 이유는 {@link MeasuringPushSenderAdapter}와 같다. 부하 구간에
 * 수천 건을 호출하면 비용이 들고 레이트 리밋에 걸리며, 무엇보다 <b>지연과 실패율을 우리가
 * 정할 수 없다.</b> 이 실험의 독립변수가 바로 그 두 값이다.
 *
 * <p>호출부 세 곳({@code FastApiAiInsightAdapter}, {@code AiHobbyCardService},
 * {@code AiActivityRecommendService})이 모두 {@code ChatClient}를 쓰고 {@code ChatClient}는
 * 이 {@code ChatModel}을 통해 호출되므로, 운영 코드를 한 줄도 바꾸지 않고 전부 가로챈다.
 *
 * <p>응답은 고정 문장이다. 요약·카드 문구 생성은 자유 문장을 그대로 쓰므로 통과한다. 활동 추천은
 * JSON 형식을 기대하므로 이 응답으로는 {@code AI_RESPONSE_INVALID}가 난다 - 1단계 측정 대상이
 * 아니다(홈 요약과 완주 카드).
 */
@Component
@Primary
@Profile("measure")
@RequiredArgsConstructor
public class MeasuringChatModel implements ChatModel {

    public static final String FIXED_RESPONSE = "주로 아침시간에 독서활동을 하셨네요!";

    private final MeasureAiSettings settings;
    private final MeasureAiRecorder recorder;

    @Override
    public ChatResponse call(Prompt prompt) {
        recorder.begin();
        boolean failed = false;
        try {
            sleep(settings.latencyMs());
            if (ThreadLocalRandom.current().nextDouble() < settings.failRate()) {
                failed = true;
                // 실제 OpenAI 장애(5xx·타임아웃)가 호출부에는 예외로 보이는 것과 같다.
                throw new IllegalStateException("측정용 LLM 장애 주입");
            }
            return new ChatResponse(List.of(new Generation(
                    AssistantMessage.builder().content(FIXED_RESPONSE).build())));
        } finally {
            recorder.end(failed);
        }
    }

    // 인터럽트는 예외로 올린다. 가짜 모델이 중간에 끊긴 호출을 성공으로 위장하면 안 된다.
    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("측정용 LLM 호출이 중단됨", e);
        }
    }
}
