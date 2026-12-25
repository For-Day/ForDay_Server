# AI 호출이 DB 트랜잭션 안에 있을 때 (#429)

LLM(OpenAI) 호출이 DB 트랜잭션 안에서 일어나는 구조를 재현하고, 트랜잭션 밖으로 빼서 같은 조건으로
다시 잰다. 알림 파이프라인 1단계(`docs/perf/notification-pipeline.md`)에서 FCM 300ms가 Hikari
대기 191개로 번진 것과 같은 구조이고, LLM은 지연이 더 길다.

> **1단계(현재 구조 재현)와 2단계(트랜잭션 분리)를 모두 측정했고 결과는 아래 `결과` 절에 있다.**
> 2단계는 LLM 호출을 트랜잭션 밖으로 빼는 것만으로는 효과가 없었고, `hibernate.connection.handling_mode`까지
> 바꿔야 풀 점유가 풀렸다(`2단계` 절의 "분리만으로는 안 풀렸다").
> `확인할 가설` 절은 측정 전에 적어 둔 가설이고, 판정은 `결과` 절에 있다.

## 대상 호출 지점

| 경로 | 트랜잭션 (1단계 측정 시점) | LLM 호출 위치 | 비고 | 2단계 후 |
|---|---|---|---|---|
| `GET /api/v2/hobbies/home` | `HobbyServiceV2#getHomeHobbyInfo` `readOnly` | `HobbyAiInsightService#resolveInsight` → `HobbyAiSummaryService#determine` | 요약 **캐시 미스일 때만** 호출. 최근 7일 기록 5건 이상 + Redis 요약 키(TTL 7일) 없음. 실패는 삼켜서 빈 문자열 | 서비스 메서드에서 `@Transactional` 제거. 조회만 `HobbyHomeTransactionSupport#loadV2`(읽기 전용 트랜잭션)에서 하고 LLM은 그 밖에서 호출 |
| `POST /hobbies/activities/{id}/record` (v1) | `ActivityService#recordActivity` | 스티커 완주 시 `createHobbyCard` → `AiHobbyCardService` | 실패하면 `AI_SERVICE_ERROR(502)`를 던진다 → 기록까지 롤백되는지가 핵심 질문 | 기록 저장은 `ActivityRecordTransactionSupport#record`에서 먼저 커밋. 카드 생성은 그 뒤 트랜잭션 밖에서 하고, LLM이 실패하면 기본 문구로 카드를 만든다 |
| `GET /hobbies/activities/ai/recommend?hobbyId=` | `HobbyService#activityAiRecommend` | `AiActivityRecommendService`, `HobbyAiSummaryService#determine` | 1단계 측정 대상 아님(가짜 응답이 JSON이 아니라 파싱 실패) | 검증(Tx1) → LLM 두 번(트랜잭션 밖) → 저장(Tx2). 단위 테스트로만 확인했고 부하 측정은 하지 않았다 |

- 완주 카드 생성(`createHobbyCard`)의 호출처는 **v1 컨트롤러의 두 엔드포인트**(`POST /hobbies/activities/{id}/record`와
  `.../record/test`, 둘 다 프로파일 제한 없음)다. v2 기록 API(`/api/v2/records`)는
  카드를 만들지 않는다. 운영에서 v1이 실제로 얼마나 쓰이는지는 **확인하지 못했다**(운영에는 지표 수집기가 없다).
- OpenAI 클라이언트 타임아웃 설정은 코드·yml에서 찾지 못했다. 기본값이 어떻게 동작하는지도 이 측정의
  관찰 대상이다.

## 확인할 가설 (결과 아님)

- **H1** LLM 지연이 늘수록 `measure_ai_inflight`와 Hikari `active`가 같이 오르고, 풀(10)이 차면 LLM과
  무관한 조회(`light_db`)의 p95가 오른다.
- **H2** LLM을 실패시키면 완주 기록 API가 502를 반환하고, DB에는 완주(66/66)가 확정되지 않는다
  (기록 롤백). 반대로 응답은 502인데 DB는 확정돼 있다면 그것도 발견이다.
- **H3** 홈 API는 LLM이 실패해도 200(요약 빈 문자열)이지만, 실패까지 걸리는 시간만큼 커넥션을 쥔다.

2단계(트랜잭션 분리) 후에는 같은 조건에서 H1의 상관(inflight ↔ active)이 끊기고, H2에서 기록이
유지되는지를 본다. 다만 **스레드는 여전히 LLM 시간만큼 점유된다** - 이 문제는 3단계(후속 이슈)의 몫이다.

## 측정 조건 (1·2단계 공통, 전부 고정)

| 항목 | 값 |
|---|---|
| 실행 환경 | 로컬 단일 인스턴스, MySQL/Redis/MongoDB 로컬. `measure` 프로파일 |
| 톰캣 스레드 | 200 (`application-measure.yml`에 명시) |
| HikariCP 커넥션 | 10 (기본값, 설정하지 않음) |
| 유저 / 기록 | 1,000명 / 5,000건 (유저당 취미 1·활동 1·기록 5) - 새 DB에서 시드 |
| 부하 | 도착률 고정(`constant-arrival-rate`) 60초. 홈 10/s(콜드 미스), 완주 기록 5/s, 무관 조회 20/s |
| LLM | `MeasuringChatModel`(가짜). 지연·실패율은 조건별 주입 |
| S3 | `--measure.ai.fake-s3=true`, copy 지연 0ms. **실측값이 아니라 LLM을 유일한 변수로 두기 위한 가정** |

- 홈 도착률이 낮은 이유: LLM 5초 x 10/s = 동시 50개라 풀 10개를 충분히 넘는다. 요약 캐시는 유저당 한 번만
  미스이므로 60초 x 10/s = 600명이 필요하다.
- **유저는 한 번만 쓴다.** 홈 요약은 한 번 만들면 7일 캐시되고, 완주는 한 번만 가능하다. 그래서 부하 전에
  `POST /measure/ai/reset`이 요약 캐시·"오늘 기록함" 키를 지우고 취미를 65/66으로 되돌린다(k6 `setup`이 호출).
- 완주 카드 경로는 취미 카드 이미지를 만들려고 S3 copy를 호출한다(역시 트랜잭션 안). 로컬에는 AWS
  자격증명이 없어 자격증명 조회 실패가 요청마다 끼므로 가짜 S3로 대체한다.

## 지표와 분모

| 지표 | 출처 | 설명 |
|---|---|---|
| 엔드포인트별 p50/p95 | k6 summary(`scenario` 태그), Grafana | 특히 `light_db`(LLM 무관) |
| 처리량·에러 | k6, Grafana | `record_ai_service_error`는 카드 실패가 기록 API 실패로 번진 건수 |
| k6가 시작하지 못한 반복 | k6 `dropped_iterations` | 서버가 버린 요청이 **아니다**. 응답이 늦어 VU가 반납되지 않아 k6가 새 반복을 못 시작한 수 - 서버 지연의 간접 지표 |
| 서버가 실제로 받은 요청 수 | Prometheus `increase(http_server_requests_seconds_count)` (엔드포인트·상태별) | k6가 응답을 기다리다 포기한 요청도 서버는 계속 처리한다. `increase()`는 외삽 때문에 ±수 % 오차 |
| Hikari 획득 타임아웃 | Prometheus `increase(hikaricp_connections_timeout_total)` | 풀 고갈이 실제 실패로 번진 횟수 |
| Hikari active/pending, 획득 대기 최대 | Grafana | 고갈 증거 |
| LLM 대기 중 호출 수 | `measure_ai_inflight` | 트랜잭션 안이면 Hikari active와 겹쳐야 한다 |
| 완주 성공 응답 수 vs DB 확정 수 | k6 `record_ok` vs `/measure/ai/stats`의 `완주_확정_취미수` | **분모는 클라이언트 응답이 아니라 DB에 확정된 완주 수**. 알림 측정에서 응답 수를 분모로 써서 정상 건을 유실로 잘못 센 경험 |
| 취미 카드 생성 수 | `/measure/ai/stats`의 `취미카드_생성수` | 완주는 확정됐는데 카드가 없는 상태가 2단계 이후 생길 수 있다 |

## 실행 방법

```bash
# 0. 서비스: MySQL(3306)·Redis(6379)는 로컬에 이미 있다. MongoDB가 필요하다(알림·AI 이력 도메인).
#    perf 컨테이너가 이미 만들어져 있으면 docker start, 없으면 docker run -d --name forday-perf-mongo -p 27017:27017 mongo:7
docker start forday-perf-mongo

# 1. 측정 스택 + RabbitMQ. 이 실험이 RabbitMQ를 쓰지는 않지만 **앱보다 먼저** 띄운다.
#    꺼진 채로 앱을 띄우면 /actuator/health가 DOWN이고 컨슈머 20개가 연결 거부 에러를 찍는다.
#    앱이 뜬 뒤에 RabbitMQ를 켜면 기동 중간에 EOFException 에러가 컨슈머 수백 개로 쏟아진다(몇 초 뒤 멈춘다).
docker compose -f docker-compose.perf.yml up -d rabbitmq prometheus grafana
# (이미 만들어진 컨테이너라면: docker start forday-perf-rabbitmq forday-perf-prometheus forday-perf-grafana)

# 2. 앱 - 반드시 새 DB로 (이미 시드된 DB는 다시 시드되지 않는다)
#    스키마는 Flyway(V1 baseline)가 만들고, 계정은 기본값 root/root (DB_USERNAME / DB_PASSWORD로 바꾼다)
./gradlew bootJar -x test
DB_URL="jdbc:mysql://localhost:3306/forday_measure_ai?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul" \
java -jar build/libs/ForDay-0.0.1-SNAPSHOT.jar --spring.profiles.active=measure \
  --measure.seed.user-count=1000 --measure.seed.record-count=5000 --measure.ai.fake-s3=true

# 3. 조건별로 k6 (앱 재기동 없이 LLM_* 값만 바꾼다). 대시보드: http://localhost:3000/d/forday-ai-tx-perf
USER_COUNT=1000 LLM_LATENCY_MS=0    k6 run --summary-export=docs/perf/results/ai-tx-stage1-latency0.json   scripts/k6/ai-call-stage1.js
USER_COUNT=1000 LLM_LATENCY_MS=2000 k6 run --summary-export=docs/perf/results/ai-tx-stage1-latency2s.json  scripts/k6/ai-call-stage1.js
USER_COUNT=1000 LLM_LATENCY_MS=5000 k6 run --summary-export=docs/perf/results/ai-tx-stage1-latency5s.json  scripts/k6/ai-call-stage1.js
USER_COUNT=1000 LLM_LATENCY_MS=2000 LLM_FAIL_RATE=1 k6 run --summary-export=docs/perf/results/ai-tx-stage1-fail100.json scripts/k6/ai-call-stage1.js
```

- 본 측정 전에 **하네스 스모크 테스트**를 한 번 돌려 사전 점검이 통과하는지 본다(수치는 쓰지 않는다):
  `USER_COUNT=1000 HOME_RATE=1 RECORD_RATE=1 LIGHT_RATE=1 DURATION_SEC=3 LLM_LATENCY_MS=0 k6 run --quiet scripts/k6/ai-call-stage1.js`.
  이 스모크가 k6 스크립트 버그를 하나 잡았다(서버가 응답을 `{status, success, data}`로 감싸는데 `data`를 안 꺼냈다).
  스모크 때문에 JVM이 예열된 상태로 본 측정이 시작된다 - 모든 조건에 똑같이 적용된다.
- `k6 setup`이 **사전 점검**을 한다: 지연 0·실패 0으로 홈과 완주 기록을 한 번씩 호출해 가짜 LLM 호출이
  정확히 1건씩 늘어나는지 확인하고, 아니면 중단한다. 하네스가 LLM 경로를 타지 않는 채로 "문제없다"는
  거짓 결과가 나오는 것을 막기 위함이다.
- 지연 0ms 조건은 **대조군**이다. LLM 지연이 없을 때 같은 부하에서 `light_db` p95가 얼마인지가 있어야
  2s/5s에서의 상승을 "LLM 때문"이라고 말할 수 있다.
- 각 조건은 **1회 측정**이다(반복 중위값이 아니다). 결과에 그렇게 적는다.

## 증거 파일 (조건마다)

Grafana 스크린샷은 찍지 않았다(이 환경에 브라우저·이미지 렌더러가 없다). 대신 `ai-call-tx` 대시보드 패널이 쓰는
쿼리를 Grafana API에서 그대로 읽어 **같은 Prometheus에서 부하 구간의 원본 시계열**을 받아 저장했다.
`*-panels.png`는 그 원본을 matplotlib으로 다시 그린 것이지 Grafana 화면이 아니다.
Grafana 화면 증거가 필요하면 `http://localhost:3000/d/forday-ai-tx-perf`에서 부하 중 직접 캡처한다.

경로 `docs/perf/results/` (조건: `latency0` / `latency2s` / `latency5s` / `fail100`)

| 파일 | 내용 |
|---|---|
| `ai-tx-stage1-{조건}.json` | k6 `--summary-export` 원본 |
| `captures/ai-tx-stage1-{조건}-k6-summary.txt` | k6 터미널 요약 전체 |
| `captures/ai-tx-stage1-{조건}-conditions.json` | 부하 직전 주입 조건과 DB 상태 |
| `captures/ai-tx-stage1-{조건}-stats-after.json` | 서버가 한가해진 뒤의 `/measure/ai/stats` |
| `captures/ai-tx-stage1-{조건}-prom.json` | 패널별 원본 시계열(2초 간격, rate 창 10초) |
| `captures/ai-tx-stage1-{조건}-server-counts.json` | 서버 측 요청 수(엔드포인트·상태별), Hikari 획득 타임아웃 횟수 |
| `captures/ai-tx-stage1-{조건}-summary.json` | 위에서 뽑은 최대값 요약 |
| `captures/ai-tx-stage1-{조건}-panels.png` | 원본 시계열을 다시 그린 그래프 |

2단계 증거는 같은 형식이고 접두사만 다르다.

| 접두사 | 무엇인가 | 조건 |
|---|---|---|
| `ai-tx-stage2a-` | **분리만 한 상태**(`handling_mode` 기본값 `DELAYED_ACQUISITION_AND_HOLD`). 분리만으로는 효과가 없었다는 증거로 남겼다 | `latency0`, `latency2s` |
| `ai-tx-stage2-` | **최종 상태**(분리 + `DELAYED_ACQUISITION_AND_RELEASE_AFTER_TRANSACTION`) | `latency0`, `latency2s`, `latency5s`, `fail100`, 대조군 재측정 `latency0-r2` |
| `ai-tx-stage2-ab{hold,rel}{1,2}` | 같은 jar에서 `handling_mode`만 바꿔 번갈아 4번 돌린 지연 0ms A/B | `abhold1`, `abrel1`, `abhold2`, `abrel2` |

- 2단계 그래프(`*-panels.png`)는 **커밋하지 않았다**. 원본 시계열(`*-prom.json`)로 다시 그릴 수 있다.
- k6 요약 JSON의 `setup_data.tokens`(측정용 게스트 JWT)는 러너가 `<redacted-jwt>`로 치환한 뒤 저장했다.

## 결과

### 1단계 - 현재 구조 (트랜잭션 안에서 호출)

각 조건 **1회** 측정, 같은 JVM에서 `지연 0ms → 2s → 5s → 실패 100%` 순서로 실행했다(JVM은 스모크로 예열됨).
수치는 모두 위 증거 파일에서 스크립트로 뽑은 값이다. 응답시간은 **k6** 기준이다(아래 한계 참고).

| | 지연 0ms (대조군) | 지연 2s | 지연 5s | 실패 100% (지연 2s) |
|---|---|---|---|---|
| 홈 p50 / p95 | 0.04 / 0.16s | 26.9 / 50.6s | 52.3 / ≥60s | 33.2 / ≥60s |
| 완주 기록 p50 / p95 | 0.04 / 0.11s | 25.9 / 49.3s | 52.9 / ≥60s | 32.8 / ≥60s |
| **LLM과 무관한 조회(setting) p50 / p95** | **0.01 / 0.02s** | **26.9 / 50.6s** | **51.3 / ≥60s** | **31.8 / 58.9s** |
| Hikari active 최대 / pending 최대 | 4 / 0 | 10 / 191 | 10 / 191 | 10 / 191 |
| 커넥션 획득 대기 최대 | 0.005s | 30.0s | 30.0s | 30.5s |
| Hikari 획득 타임아웃 횟수 | 0 | 6 | 292 | 46 |
| 톰캣 busy 최대 (최대 200) | 3 | 200 | 200 | 200 |
| `measure_ai_inflight` 최대 | 0 | 10 | 10 | 10 |
| 가짜 LLM 호출률 최대 (30~60초 구간) | 15.0/s | 4.9/s | 2.1/s | 3.8/s |
| 서버가 낸 500 / 401 (3개 엔드포인트, 502 제외) | 0 / 0 | 1 / 0 | 221 / 67 | 24 / 21 |
| 완주 기록: k6 성공 응답 / 서버가 받은 수 / **DB 완주 확정** | 301 / ≈307 / 301 | 136 / ≈214 / **212** | 50 / ≈182 / **142** | 0 / ≈199 / **0** |
| 완주 기록 502 (AI_SERVICE_ERROR) | 0 | 0 | 0 | 서버 196 / k6 105 |
| k6 `dropped_iterations` | 0 | 689 | 868 | 794 |
| k6 종료 후 서버 정리 시간 | - | - | 68.4s | 3.7s |

가설 판정:

- **H1 확인.** LLM 대기 호출 수와 Hikari active가 같이 10(풀 크기)에 붙고, 지연 2초에서 LLM과 무관한 `/setting`의
  p95가 0.02s → 50.6s가 된다. 톰캣 스레드 200개가 모두 찬다.
- **H2 확인.** LLM이 실패하면 완주 기록 API가 502를 돌려주고, **DB에는 완주(66/66)도, 방금 남긴 활동 기록도 남지 않는다**
  (완주 확정 0건, 부하 시작 이후 신규 기록 0건). 사용자가 마지막 기록을 하고 실패 화면을 본다.
- **H3 확인.** 홈 API는 LLM이 100% 실패해도 200(서버 측 384건)이다. 요약만 빈 문자열이다. 그러나 실패까지
  걸리는 2초 동안 커넥션을 쥐어서 풀이 똑같이 고갈된다.

측정이 드러낸 것(계획에 없던 관찰):

1. **LLM 처리량 상한 = 풀 크기 / LLM 지연.** 관측 최대 호출률 4.9/s(상한 10÷2s=5), 2.1/s(상한 10÷5s=2)로 거의 정확히 맞는다.
   도착률 15/s를 받으려면 LLM 지연 0.67s 이하여야 한다.
2. **풀 고갈이 클라이언트에는 401로 보인다.** 5초 조건에서 서버가 낸 401이 67건이다. `JwtTokenFilter`가 요청마다
   `findBySocialId`로 DB를 조회하는데(코드 확인), 풀 타임아웃 예외가 `catch (Exception e)`에 걸려
   `INVALID_TOKEN`(401)로 응답된다(앱 로그 `JWT Filter Unexpected Error` + `CannotCreateTransactionException`으로 확인).
   유효한 토큰이 "유효하지 않은 토큰"으로 거절된다. **#429의 범위 밖**이므로 별도 이슈 후보다.
   클라이언트 앱이 401에 어떻게 반응하는지는 확인하지 못했다.
3. **응답과 DB가 어긋난다.** 지연 2초에서 k6가 받은 완주 성공 응답은 136건인데 DB 완주 확정은 212건, 5초에서는 50건 대 142건이다.
   클라이언트가 포기한 요청을 서버가 큐에서 계속 처리해(5초 조건은 k6 종료 후 68초) 완주를 확정한다.
   사용자는 타임아웃을 보지만 DB에는 완주가 반영된다.
4. **LLM이 실패해도 풀 점유 시간은 줄지 않는다.** 실패 100%에서도 pending 191, 획득 대기 30.5초다. 호출이 2초 뒤 실패해도
   그 2초 동안 커넥션을 쥔다.
5. **측정 도구도 막힌다.** 지연 5s·실패 100%에서 k6 teardown(`/measure/ai/stats`)이 60초 타임아웃으로 종료코드 101이 났다.
   `stats`가 DB 조회를 하므로 같은 풀 고갈에 걸린다. 서버가 한가해진 뒤 읽은 `stats-after`를 증거로 썼다.

### 2단계 - 트랜잭션 밖으로 분리

#### 바꾼 것

- **홈 요약**(v1·v2): 서비스 메서드의 `@Transactional`을 없애고 조회만 별도 빈(`HobbyHomeTransactionSupport`)의
  읽기 전용 트랜잭션으로 옮겼다. LLM(`resolveInsight`)은 그 밖에서 호출한다.
- **활동 추천**(v1): 검증(Tx1) → LLM 두 번(밖) → 저장(Tx2). LLM이 실패하면 저장하지 않고 호출 횟수 카운터를 되돌린다.
- **완주 기록**: 기록 저장을 먼저 커밋(Tx1)하고, 그 뒤 트랜잭션 밖에서 카드를 만든다. 카드 생성이 실패해도 기록은 남는다.
  LLM이 실패하면 카드 문구를 기본 문구(`꾸준히 쌓아온 기록들이 멋진 결실을 맺었네요!`)로 대체한다. 응답 규약은 그대로다
  (LLM 실패에도 200, `extensionCheckRequired`). 카드 생성의 다른 실패(DB·S3)는 기록이 이미 커밋됐으므로 로그만 남기고 삼킨다.
- **같은 빈 안에서 호출하면 프록시를 거치지 않아** 트랜잭션이 안 걸리므로 Tx1/Tx2는 별도 빈에 뒀다(`HobbyCoverTransactionSupport`와 같은 패턴).
- **`@CallsLlm` + ArchUnit 규칙 두 개**: S6 "`@Transactional` 메서드(또는 `@Transactional` 클래스의 메서드)가 `@CallsLlm` 메서드를 직접 부르지 않는다",
  S7 "`ChatClient`를 직접 쓰는 메서드는 `@CallsLlm`이다". 직접 호출만 잡는다(람다·간접 호출은 못 본다).
- **`application.yml`: `spring.jpa.properties.hibernate.connection.handling_mode = DELAYED_ACQUISITION_AND_RELEASE_AFTER_TRANSACTION`.**
  아래 "분리만으로는 안 풀렸다"의 결과로 들어간 **전역 설정**이다.

#### 분리만으로는 안 풀렸다

LLM을 트랜잭션 밖으로 빼고 1단계와 같은 조건으로 재측정했는데(`stage2a`), **지연 2초에서 결과가 1단계와 같았다**.

| 지연 2s | 1단계 | 분리만 (`stage2a`) |
|---|---|---|
| 홈 p50 / p95 | 26.9 / 50.6s | 28.2 / 47.6s |
| LLM과 무관한 `/setting` p50 / p95 | 26.9 / 50.6s | 27.2 / 46.8s |
| Hikari active / pending 최대 | 10 / 191 | 10 / 191 |
| 커넥션 획득 대기 최대 | 30.0s | 29.0s |

원인을 세 가지로 좁혔다.

1. **스레드 덤프**(`jstack`): 가짜 LLM에서 자는 스레드 10개에 `TransactionInterceptor` 프레임이 없고, Hikari 대기가 191개였다. 트랜잭션은 끝났는데 커넥션을 쥐고 있다는 뜻이다.
2. **Hikari 누수 탐지**(`leak-detection-threshold=3000`): 3초 넘게 쥔 커넥션 44건이 전부 `HobbyHomeTransactionSupport#loadV2`, `ActivityRecordTransactionSupport#record`의 **트랜잭션 시작 지점**에서 잡혔다.
3. **원인**: Spring의 `HibernateJpaVendorAdapter`는 `hibernate.connection.handling_mode`를 `DELAYED_ACQUISITION_AND_HOLD`로 둔다. 거기에 OSIV가 켜져 있어(끈 적 없다) `EntityManager`가 요청이 끝날 때까지 살아 있고,
   짧은 트랜잭션에서 얻은 커넥션을 **응답이 나갈 때까지** 쥔다.

`DELAYED_ACQUISITION_AND_RELEASE_AFTER_TRANSACTION`으로 바꾸고 같은 누수 탐지를 다시 돌리자 누수 이벤트가 44건에서 1건(k6의 게스트 로그인, 하네스)으로 줄었다.
이 설정은 엔티티 관리나 지연 로딩 동작을 바꾸지 않고 **커넥션이 풀로 돌아가는 시점**만 바꾼다(OSIV는 그대로).
`HibernateConnectionHandlingTest`가 트랜잭션 안에서는 Hikari active가 1, 끝난 뒤에는 0인지 확인하고, 설정을 `HOLD`로 되돌리면 실패한다.

> 분리만으로 효과가 날 것이라고 가정하고 구현을 끝냈다면 이 PR은 "분리했다"는 서술과 "측정이 그대로"라는 사실이 어긋난 채 나갔을 것이다. 측정이 가정을 잡았다.

#### 결과 (분리 + `RELEASE_AFTER_TRANSACTION`)

1단계와 **같은 조건**(톰캣 200, Hikari 10, 유저 1,000, 부하 60초, 같은 k6 시나리오, 가짜 LLM·가짜 S3)에서 조건별 **1회**. 새 DB `forday_measure_ai_s2`에서 시드했다.
수치는 k6 기준이고 증거는 `ai-tx-stage2-{조건}*`이다.

| | 지연 0ms (대조군) | 지연 2s | 지연 5s | 실패 100% (지연 2s) |
|---|---|---|---|---|
| 홈 p50 / p95 | 0.07 / 0.69s | **2.34 / 4.06s** (1단계 26.9 / 50.6) | **5.37 / 6.50s** (52.3 / ≥60) | **2.23 / 2.72s** (33.2 / ≥60) |
| 완주 기록 p50 / p95 | 0.06 / 0.46s | **2.22 / 3.68s** (25.9 / 49.3) | **5.25 / 6.49s** (52.9 / ≥60) | **2.05 / 2.25s** (32.8 / ≥60) |
| **LLM과 무관한 조회(setting) p50 / p95** | 0.01 / 0.02s | **0.01 / 0.27s** (26.9 / 50.6) | **0.01 / 0.24s** (51.3 / ≥60) | **0.01 / 0.02s** (31.8 / 58.9) |
| Hikari active 최대 / pending 최대 | 3 / 0 | 10 / 34 (10 / 191) | 8 / 0 (10 / 191) | 7 / 0 (10 / 191) |
| 커넥션 획득 대기 최대 | 0.42s (0.005) | 2.00s (30.0) | 2.00s (30.0) | 0.50s (30.5) |
| Hikari 획득 타임아웃 횟수 | 0 | 0 (6) | 0 (292) | 0 (46) |
| 톰캣 busy 최대 (최대 200) | 5 (3) | 71 (200) | 89 (200) | 38 (200) |
| `measure_ai_inflight` 최대 | 1 (0) | 62 (10) | 87 (10) | 36 (10) |
| 가짜 LLM 호출률 최대 (30~60초 구간) | 약 15/s | 약 15/s (4.9) | 약 15/s (2.1) | 약 15/s (3.8) |
| 완주 기록: k6 성공 응답 / **DB 완주 확정** / 취미 카드 | 301 / 301 / 301 | **301 / 301 / 301** (136 / 212 / -) | **295 / 295 / 295** (50 / 142 / 142) | **301 / 301 / 301** (0 / 0 / 0) |
| 완주 기록 502 | 0 | 0 | 0 | **0** (서버 196) |
| k6 `dropped_iterations` | 0 | 4 (689) | 25 (868) | 0 (794) |
| k6 종료 후 서버 정리 시간 | 0.9s | 1.7s | 2.0s (68.4) | 2.1s (3.7) |

괄호는 1단계 값이다(1단계 표에 값이 없는 칸은 비웠다). 서버 측 상태 코드는 네 조건 모두 200뿐이었다(500·401·502 없음).

가설 판정:

- **H1 (inflight ↔ active 상관)이 끊겼다.** 지연 2초에서 대기 중 LLM 호출이 62개인데 Hikari active는 10을 넘지 않는다(1단계는 10과 10이 붙어 있었다). 5초에서는 inflight 87, active 8이다.
  LLM과 무관한 `/setting` p95가 50.6초 → 0.27초(2초), ≥60초 → 0.24초(5초)가 됐다.
- **H2 (기록 유지)가 맞다.** LLM이 100% 실패해도 완주 기록 301건이 모두 DB에 확정됐고(1단계 0건) 502는 0건이다.
  취미 카드 301장이 전부 생겼고, DB에서 확인하니 **내용은 기본 문구 하나(`DEFAULT_CONTENT`) × 301**이었다.
- **H3 (홈은 실패해도 200)은 그대로 200**이고, 실패까지 걸리는 시간 동안 커넥션을 쥐지 않는다(실패 100%에서 active 최대 7, 획득 타임아웃 0).
- **LLM 처리량 상한(풀 크기 ÷ LLM 지연)이 사라졌다.** 호출률이 네 조건 모두 약 15/s까지 올라간다(1단계: 15.0 → 4.9 → 2.1 → 3.8).
- **완주 응답과 DB가 일치한다**(2초 301/301, 5초 295/295). 1단계에서 보이던 "클라이언트는 타임아웃인데 DB는 확정" 어긋남이 없다.
- 스모크로 만든 카드 문구가 LLM 응답 그대로(기본 문구가 아님)임을 확인했다. 트랜잭션 밖에서 `hobby.getUser()`를 읽어도 지연 로딩 문제가 없다.

#### 지연 0ms 대조군이 1단계보다 느리다 - 원인 미확인

| 지연 0ms | 1단계 | 분리만 (`stage2a`) | 최종 (`stage2`) | 최종 재측정 (`latency0-r2`) |
|---|---|---|---|---|
| 홈 p50 / p95 | 0.04 / 0.16s | 0.03 / 0.17s | 0.07 / 0.69s | 0.49 / 1.65s |
| 완주 기록 p50 / p95 | 0.04 / 0.11s | 0.04 / 0.14s | 0.06 / 0.46s | - |
| `/setting` p50 / p95 | 0.01 / 0.02s | 0.01 / 0.01s | 0.01 / 0.02s | - |

최종 상태의 대조군이 이전보다 느리게 나왔고, 한 번 더 돌린 값은 훨씬 더 느렸다. 이 차이가 `RELEASE_AFTER_TRANSACTION`의 건당 비용인지, 측정 환경의 흔들림인지 가르려고
**같은 jar에서 `handling_mode`만 바꿔 번갈아 4번**(`HOLD`, `RELEASE`, `HOLD`, `RELEASE`) 지연 0ms로 돌렸다.

| 지연 0ms, 같은 jar | `HOLD` #1 | `RELEASE` #1 | `HOLD` #2 | `RELEASE` #2 |
|---|---|---|---|---|
| 홈 p50 / p95 | 0.73 / 2.89s | 0.93 / 4.64s | 0.49 / 4.24s | 0.29 / 2.30s |
| 완주 기록 p50 / p95 | 0.71 / 2.73s | 0.77 / 6.52s | 0.41 / 4.38s | 0.21 / 2.69s |
| `/setting` p50 / p95 | 0.07 / 2.10s | 0.02 / 2.19s | 0.02 / 3.13s | 0.01 / 0.67s |
| Hikari active / pending 최대 | 10 / **45** | 9 / **0** | 10 / **97** | 7 / **0** |
| 톰캣 busy 최대 | 51 | 20 | 107 | 10 |
| Hikari 획득 타임아웃 | 0 | 0 | 0 | 0 |

(증거: `ai-tx-stage2-ab{hold,rel}{1,2}*`. 순서는 표의 왼쪽부터 실행한 순서다.)

- **`RELEASE`가 건당 비용을 더한다는 증거는 없다.** 홈 p50은 `HOLD` 0.73·0.49s, `RELEASE` 0.93·0.29s로 **같은 설정끼리의 차이가 설정 사이의 차이보다 크다.**
  첫 쌍에서는 `RELEASE`가 느리고 둘째 쌍에서는 빠르다. 반복 2번으로는 20% 안팎의 작은 차이를 가를 수 없으므로 **작은 비용이 있을 가능성은 배제하지 못한다.**
- **0ms 대조군이 느린 것은 `RELEASE` 탓이 아니다.** `HOLD`로 돌려도 1단계(홈 p50 0.04s)보다 10배 이상 느리다. 같은 머신에서 시간이 지나며 환경이 느려졌다. **원인은 찾지 못했다**(로컬 단일 머신에서 k6·앱·DB·도커가 CPU를 나눠 쓴다).
- **풀 점유는 방향이 일관된다.** `HOLD`는 LLM 지연이 0인데도 환경이 느려지자 풀이 찼다(pending 45·97). `RELEASE`는 두 번 다 pending 0이다.
  커넥션을 응답이 나갈 때까지 쥐면 느린 환경에서 풀이 병목이 된다는 원인 설명과 맞는다.
- 따라서 **2s·5s·실패 조건의 1단계 대비 개선(홈 p95 50.6 → 4.06s 등)은 대조군의 흔들림(0.16 → 0.69s)보다 한 자릿수 이상 크다.** 다만 최종 상태의 0ms 값은 깨끗한 기준선이 아니다.

#### 구현과 함께 확인한 것

- 전체 테스트 `./gradlew test`: 224개 중 실패 0, 건너뜀 6(기존 `@ArchIgnore` 규칙).
- **음성 확인**: 홈·활동 추천·완주 기록에 `@Transactional`을 다시 붙이면 S6와 경계 테스트가 실패하고 메시지가 해당 메서드를 가리킨다.
  `AiHobbyCardService#requestHobbyCardContentAI`에서 `@CallsLlm`을 빼면 S7이 실패한다. `handling_mode`를 `HOLD`로 덮어쓰면 `HibernateConnectionHandlingTest`가 실패한다.
- 경계 테스트(`AiCallTransactionBoundaryTest`, `ActivityRecordTransactionBoundaryTest`)는 `TransactionProbe`(실제 Spring 프록시 + 아무것도 안 하는 트랜잭션 매니저)로
  "LLM 호출 시점에 트랜잭션 안인가"를 직접 확인한다. 기대 순서: 홈 `load:true → llm:false`, 추천 `validate:true → llm:false → llm:false → save:true`, 완주 `record-save:true → card:false`.

#### 아직 남은 것 (2단계가 풀지 않았다)

- **톰캣 스레드는 여전히 LLM 시간만큼 점유된다.** 2초에서 busy 최대 71, 5초에서 89(최대 200)다. 풀(10)은 풀렸지만 LLM이 더 느려지거나 도착률이 더 높으면 이 한도가 다음 병목이다. **3단계(별도 이슈)의 몫**이다.
- **2초 조건에 풀 포화 순간이 한 번 남아 있다.** 부하 약 54초 지점의 2초 샘플 한 번에서 active 10 / pending 34가 나왔다. active 평균은 2.12다. 원인은 찾지 못했다.
  그래서 `/setting` p95도 0.27 / 0.24초로 대조군(0.02초)보다 높다. **회복이 완전하지는 않다.**
- **카드 생성 직전에 프로세스가 죽으면 카드를 영영 못 만든다.** 기록은 이미 커밋됐고, 이후 `validateCanRecord`가 `STICKER_COMPLETION_REACHED`로 막아서 다시 시도할 길이 없다. 보정 작업(재시도 큐 등)은 이 이슈 범위 밖이다.
- **완주 기록 트랜잭션 안에 S3 `HEAD`(`validateExists`)가 아직 있다.** 가짜 S3는 지연이 0이라 이번 측정에는 안 보인다. 실제 S3 지연은 점유 시간에 더해진다.

## 알려진 한계

- 로컬 단일 머신에서 k6와 앱이 CPU를 나눠 쓴다. 각 조건 1회라 반복 분산을 모른다. 한 번은 측정 도중 PC가 절전에 들어가
  (k6 벽시계 약 20시간 점프) 그 실행(`fail100`)을 버리고 처음부터 다시 돌렸다. 러너는 이제 k6 소요가 10분을 넘으면 중단한다.
- **Prometheus의 p95(10초 창)는 30.0s에서 잘린다**(히스토그램 최상위 버킷). 그래서 응답시간은 k6 값만 쓴다.
  k6 `≥60s`는 k6 기본 요청 타임아웃 60초에 걸린 값이라 실제 p95는 더 길 수 있다.
- 서버 측 요청 수는 `increase()` 외삽 때문에 ±수 %이고 사전 점검 요청 1~2건이 섞일 수 있다
  (지연 0ms에서 k6 601/301 대비 서버 613/307로 약 2% 높게 나온 것이 그 오차다).
- k6 `constant-arrival-rate`는 `도착률 x 시간 + 1`건을 실행한다(홈 601, 기록 301, 무관 1,201).
- 가짜 LLM은 고정 지연이다. 실제 OpenAI의 지연 분포(꼬리)는 반영하지 않는다. 실제 분포는 #426(호출 지연·토큰 계측)이
  쌓이면 주입값을 보정한다.
- 홈 요약의 캐시 미스 비율은 전원 미스(최악)로 가정했다. 운영 비율은 모른다.
- 완주 카드 경로는 v1 컨트롤러(`/record`, `/record/test`)에서만 열린다. 운영에서 v1이 얼마나 쓰이는지는 모른다.
- 가짜 S3(지연 0)는 완주 경로의 트랜잭션 점유 시간을 실제보다 짧게 만든다.
- HikariCP `connectionTimeout`은 기본 30초이고 톰캣 200, 풀 10이다. 이 값을 바꾸면 결과도 달라진다(이 측정은 기본값 기준).
- **2단계 한계**
  - 각 조건 1회다. 0ms 대조군은 1단계보다 느려졌고(원인 미확인) 같은 jar의 A/B 4회로도 `RELEASE`의 작은 비용 여부를 가르지 못했다.
  - **`handling_mode`는 전역 설정이다.** 운영에도 그대로 적용되고, 이 측정은 LLM 호출 경로 3곳만 봤다. 엔티티 관리와 지연 로딩 자체는 안 바뀌지만, **트랜잭션 밖에서 일어나는 지연 로딩이
    이 설정에서 커넥션을 어떻게 얻고 돌려주는지는 확인하지 못했다.** 전체 테스트(224개)는 통과했다. 운영 트래픽으로는 확인하지 못했다.
  - 지연 0ms에서 서버 측 요청 수(Prometheus)가 k6보다 약 9% 적었다(`stage2-latency0`: 545 / 272 / 1,088 대 601 / 301 / 1,201). k6와 DB는 301건으로 일치한다. 원인은 모른다(A/B 4회는 k6 대비 ±5% 이내였다).
  - 2초 조건의 풀 포화 한 순간(active 10 / pending 34)과 `/setting` p95 0.27초는 원인을 찾지 못했다.
  - 활동 추천은 단위 테스트로 트랜잭션 경계만 확인했고 부하 측정은 하지 않았다.
  - ArchUnit S6는 **직접 호출만** 잡는다. 람다 안이나 한 단계 건너 호출하는 경로, `@CallsLlm`이 없는 래퍼를 거치는 경로는 못 본다(S7이 `ChatClient`를 직접 쓰는 메서드에 `@CallsLlm`을 강제해서 일부를 보완한다).
  - 완주 기록의 스티커 수·취미 카드 수 갱신(`User#obtainSticker`, `obtainHobbyCard`)은 **2단계 이전부터 DB에 저장되지 않았다**
    (`JwtTokenFilter`가 OSIV 밖에서 `User`를 읽어 준영속 상태다. 측정 DB에서 `users.total_collected_sticker_count`, `hobby_card_count`의 최댓값이 기록 6,830건 뒤에도 0이다).
    2단계는 이 호출을 그대로 유지했다. 사용자에게 보이는 쪽은 **카드 수뿐**이었고(`GetHobbyInProgressResDto`), 스티커 수는 응답이 취미별 스티커 합으로 계산해서 영향이 없었다. #435에서 처리했다.
