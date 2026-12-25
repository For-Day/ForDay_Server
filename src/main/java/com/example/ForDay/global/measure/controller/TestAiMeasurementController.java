package com.example.ForDay.global.measure.controller;

import com.example.ForDay.global.measure.service.MeasureAiService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * #429 AI 호출 측정 제어·조회 엔드포인트. {@code measure} 프로파일 전용.
 *
 * <p>{@code Test}로 시작하는 이름은 ArchUnit S3(Docs 인터페이스 구현) 제외 대상이 되기 위함이다
 * ({@link TestNotificationMeasurementController}와 같다). {@code /measure/**}는
 * {@code SecurityConfig}에서 열려 있다.
 */
@RestController
@Profile("measure")
@RequiredArgsConstructor
@RequestMapping("/measure/ai")
public class TestAiMeasurementController {

    private final MeasureAiService measureAiService;

    /** 부하 중·후에 브라우저로 열어 화면째 캡처한다. 현재 주입 조건이 같이 나온다. */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return measureAiService.stats();
    }

    /** 앱을 재기동하지 않고 LLM 지연·실패율을 바꾼다. 바꾸지 않을 값은 생략한다. */
    @PostMapping("/config")
    public Map<String, Object> config(@RequestParam(required = false) Long latencyMs,
                                      @RequestParam(required = false) Double failRate,
                                      @RequestParam(required = false) Long s3CopyLatencyMs) {
        return measureAiService.updateSettings(latencyMs, failRate, s3CopyLatencyMs);
    }

    /** 부하를 걸기 직전에 호출한다. 완주 경로를 다시 장전하고 캐시·계수기를 비운다. */
    @PostMapping("/reset")
    public Map<String, Object> reset() {
        return measureAiService.reset();
    }

    @GetMapping("/targets")
    public List<Map<String, Object>> targets() {
        return measureAiService.targets();
    }
}
