package com.example.ForDay.global.measure.service;

import com.example.ForDay.domain.hobby.service.HobbyAiSummaryService;
import com.example.ForDay.domain.record.service.TodayRecordRedisService;
import com.example.ForDay.global.measure.MeasureAiRecorder;
import com.example.ForDay.global.measure.MeasureAiSettings;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * #429 AI 호출 측정의 상태 조회·초기화. {@code measure} 프로파일 전용.
 *
 * <p>측정 대상은 {@code ReactionMeasurementSeeder}가 만든 유저({@code measure_user_N})다.
 * 시드에는 유저당 취미 1개·활동 1개·기록 5건이 있어 홈 요약 조건(최근 7일 기록 5건 이상)은
 * 만족하지만, 완주 기록 경로는 "스티커 65/66 + 목표일 66"인 취미가 필요하다. 그 상태는
 * 한 번 쓰면 사라지므로(완주하면 66이 된다) 측정 전에 매번 되돌려야 한다 - {@link #reset()}.
 *
 * <p>스키마를 직접 SQL로 다룬다. JPA 엔티티로 하면 측정 상태를 만들려고 운영 도메인 메서드를
 * 우회하는 코드가 도메인에 생긴다.
 */
@Service
@Profile("measure")
@RequiredArgsConstructor
public class MeasureAiService {

    /** {@code ReactionMeasurementSeeder.SOCIAL_ID_FORMAT}의 LIKE 패턴. {@code _}는 이스케이프한다. */
    private static final String MEASURE_USER_PATTERN = "measure\\_user\\_%";
    private static final int STICKER_COMPLETE = 66;

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    /**
     * 홈 요약 캐시({@code HobbyAiSummaryService})가 쓰는 템플릿. 키 직렬화를 지정하지 않아 키가 JDK 직렬화 바이트로
     * 저장되므로 {@link StringRedisTemplate}으로는 같은 이름의 키를 지울 수 없다 - 반드시 같은 템플릿으로 지운다.
     */
    private final RedisTemplate<String, Object> redisObjectTemplate;
    private final MeasureAiRecorder recorder;
    private final MeasureAiSettings settings;
    private final TodayRecordRedisService todayRecordRedisService;

    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("설정", settingsView());

        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("호출수", recorder.calls());
        llm.put("실패수", recorder.failures());
        llm.put("지금_응답_대기중", recorder.inflight());
        result.put("가짜_LLM", llm);

        // 완주 기록의 "성공 응답 수"는 k6가 센다. 여기는 DB에 실제로 확정된 쪽이다. 둘이
        // 다르면(응답은 실패인데 DB는 완주, 또는 반대) 그 자체가 측정 결과다.
        Map<String, Object> db = new LinkedHashMap<>();
        db.put("측정유저수", count("SELECT COUNT(*) FROM users WHERE social_id LIKE ?"));
        db.put("완주_확정_취미수", count("SELECT COUNT(*) FROM user_hobbies h JOIN users u ON u.user_id = h.user_id "
                + "WHERE u.social_id LIKE ? AND h.current_sticker_num = " + STICKER_COMPLETE));
        db.put("완주_대기_취미수", count("SELECT COUNT(*) FROM user_hobbies h JOIN users u ON u.user_id = h.user_id "
                + "WHERE u.social_id LIKE ? AND h.current_sticker_num = " + (STICKER_COMPLETE - 1)));
        db.put("취미카드_생성수", count("SELECT COUNT(*) FROM hobby_cards c JOIN users u ON u.user_id = c.user_id "
                + "WHERE u.social_id LIKE ?"));
        result.put("DB", db);
        return result;
    }

    public Map<String, Object> updateSettings(Long latencyMs, Double failRate, Long s3CopyLatencyMs) {
        settings.update(latencyMs, failRate, s3CopyLatencyMs);
        return settingsView();
    }

    /**
     * 측정 직전 상태로 되돌린다. 부하를 걸기 전에 반드시 호출한다.
     *
     * <ol>
     *   <li>가짜 LLM 계수기 초기화</li>
     *   <li>취미 카드 삭제, 취미를 "스티커 65/66 + 목표일 66 + 진행 중"으로 되돌림(완주 경로 장전)</li>
     *   <li>기록 시각을 지금으로 갱신 - 홈 요약은 최근 7일 기록을 센다. 시드가 오래됐으면 요약 자체가
     *       생략되어 LLM 경로를 타지 않는다.</li>
     *   <li>Redis: 홈 요약 캐시와 "오늘 기록함" 키 삭제 - 요약 캐시가 남아 있으면 LLM을 안 부르고,
     *       오늘 키가 남아 있으면 완주 기록이 {@code ALREADY_RECORDED_TODAY}로 거절된다.</li>
     * </ol>
     */
    public Map<String, Object> reset() {
        recorder.reset();

        int cardsDeleted = jdbcTemplate.update(
                "DELETE c FROM hobby_cards c JOIN users u ON u.user_id = c.user_id WHERE u.social_id LIKE ?",
                MEASURE_USER_PATTERN);
        int hobbiesArmed = jdbcTemplate.update(
                "UPDATE user_hobbies h JOIN users u ON u.user_id = h.user_id "
                        + "SET h.status = 'IN_PROGRESS', h.goal_days = ?, h.current_sticker_num = ?, h.deleted = b'0' "
                        + "WHERE u.social_id LIKE ?",
                STICKER_COMPLETE, STICKER_COMPLETE - 1, MEASURE_USER_PATTERN);
        int recordsRefreshed = jdbcTemplate.update(
                "UPDATE activity_records r JOIN users u ON u.user_id = r.user_id "
                        + "SET r.created_at = NOW(6), r.deleted = b'0' WHERE u.social_id LIKE ?",
                MEASURE_USER_PATTERN);

        List<String> summaryKeys = new ArrayList<>();
        List<String> recordKeys = new ArrayList<>();
        jdbcTemplate.query(
                "SELECT u.social_id, u.user_id, h.user_hobby_id FROM users u "
                        + "JOIN user_hobbies h ON h.user_id = u.user_id WHERE u.social_id LIKE ?",
                rs -> {
                    String socialId = rs.getString("social_id");
                    String userId = rs.getString("user_id");
                    long hobbyId = rs.getLong("user_hobby_id");
                    summaryKeys.add(HobbyAiSummaryService.AI_USER_SUMMARY_FORMAT.formatted(socialId, hobbyId));
                    recordKeys.add(todayRecordRedisService.createRecordKey(userId, hobbyId));
                },
                MEASURE_USER_PATTERN);
        // 두 키는 직렬화가 다른 템플릿이 쓴다. 서로 바꿔 지우면 조용히 아무것도 안 지워진다.
        Long summaryDeleted = summaryKeys.isEmpty() ? 0L : redisObjectTemplate.delete(summaryKeys);
        Long recordDeleted = recordKeys.isEmpty() ? 0L : redisTemplate.delete(recordKeys);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("삭제한_취미카드", cardsDeleted);
        result.put("완주_장전한_취미", hobbiesArmed);
        result.put("시각_갱신한_기록", recordsRefreshed);
        result.put("삭제한_요약캐시_키", summaryDeleted == null ? 0 : summaryDeleted);
        result.put("삭제한_오늘기록_키", recordDeleted == null ? 0 : recordDeleted);
        return result;
    }

    /**
     * k6가 대상을 고르는 데 쓴다. {@code index}는 {@code measure_user_{index}}의 번호라
     * {@code /auth/guest}로 받은 토큰 배열의 위치와 맞춘다.
     */
    public List<Map<String, Object>> targets() {
        return jdbcTemplate.query(
                "SELECT CAST(SUBSTRING(u.social_id, 14) AS UNSIGNED) AS idx, h.user_hobby_id AS hobby_id, "
                        + "MIN(a.user_activity_id) AS activity_id "
                        + "FROM users u JOIN user_hobbies h ON h.user_id = u.user_id "
                        + "JOIN user_activities a ON a.user_hobby_id = h.user_hobby_id "
                        + "WHERE u.social_id LIKE ? GROUP BY idx, h.user_hobby_id ORDER BY idx",
                (rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("index", rs.getLong("idx"));
                    row.put("hobbyId", rs.getLong("hobby_id"));
                    row.put("activityId", rs.getLong("activity_id"));
                    return row;
                },
                MEASURE_USER_PATTERN);
    }

    private Map<String, Object> settingsView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("LLM_지연_ms", settings.latencyMs());
        view.put("LLM_실패율", settings.failRate());
        view.put("S3_copy_지연_ms(가정값)", settings.s3CopyLatencyMs());
        return view;
    }

    private long count(String sql) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, MEASURE_USER_PATTERN);
        return value == null ? 0L : value;
    }
}
