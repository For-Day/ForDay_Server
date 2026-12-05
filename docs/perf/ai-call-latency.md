# AI 호출 지연·토큰 계측

AI 추천(취미 카드, 활동 추천, 활동 요약)은 외부 모델을 동기로 호출해서 사용자가 가장 오래 기다리는 구간이다.
어디를 줄일지 정하려면 먼저 **얼마나 걸리고, 무엇에 비례하는지**를 알아야 하는데, 지금까지 `ai_call_logs`에는
프롬프트·응답·성공 여부만 있고 지연과 토큰 수가 없었다. 이 문서는 그 계측과 분석 방법을 정리한다.

> 이 문서의 "측정 결과"는 **아직 비어 있다.** 계측은 구현됐고, 운영에서 호출이 쌓여야 채울 수 있다.
> 가입자가 적고 AI 호출에 일일 한도(3회)가 있어 표본이 천천히 쌓인다. 표본이 모이기 전에는 개선 수치를 적지 않는다.

## 무엇을 재는가

| 값 | 어디에 남는가 | 용도 |
|---|---|---|
| 모델 호출 지연(ms) | `ai_call_logs.latencyMs`, Prometheus `ai_call_latency_seconds` | 얼마나 기다렸나 (성공·실패 모두) |
| 프롬프트/출력/전체 토큰 | `ai_call_logs.promptTokens·completionTokens·totalTokens`, Prometheus `ai_call_tokens` | 지연이 무엇에 비례하나 |

- Prometheus 지표는 `outcome`(success/error), `model` 태그와 p50/p95/p99를 가진다. Mongo 없이 Grafana에서 바로 본다.
- `ai_call_logs`는 호출 종류(`callType`)별 분석에 쓴다 - Prometheus 지표에는 호출 종류 태그가 없다.
- 호출이 실패해도 지연은 남는다(타임아웃·재시도로 얼마나 기다렸는지가 실패에서 가장 궁금한 값이다). 토큰 수는 없다.
- 모델이 usage를 돌려주지 않으면 토큰 필드는 null이다. Spring AI는 이 경우 0으로 채운 빈 값을 주는데,
  그대로 두면 "토큰 0개, 지연 N초"가 분석을 왜곡해서 전부 0이면 null로 취급한다.

## 어떻게 붙였나

호출 지점(`Ai*Service`)은 `entity()`/`content()`로 응답을 벗겨 받아서 토큰 정보가 있는 `ChatResponse`에 접근할 수 없다.
응답 타입을 바꾸면 서비스 4곳과 테스트 4곳을 다 고쳐야 해서, **ChatClient 어드바이저**(`AiCallMetricsAdvisor`)가
모든 호출을 한곳에서 재도록 했다.

```
Ai*Service → ChatClient → [AiCallMetricsAdvisor: 시작 시각, 응답의 usage] → 모델
                              │
                              ├─ Micrometer 지표
                              └─ AiCallMetricsHolder(ThreadLocal) → AiCallLogService#record → ai_call_logs
```

한계: 지표를 로그까지 ThreadLocal로 넘긴다. 호출이 동기이고 곧바로 같은 스레드에서 로그를 남긴다는 가정 위에 있다.
어드바이저가 매 호출 시작 때 값을 비워서 다른 호출의 지표가 섞이지는 않지만, **로그 저장을 비동기로 바꾸면 이
방식은 깨진다**(그때는 응답 타입을 바꿔 값을 직접 넘겨야 한다).

## 분석: 지연이 출력 토큰에 비례하는가

```bash
mongoexport --db forday --collection ai_call_logs \
  --query '{"success":true,"latencyMs":{"$ne":null},"completionTokens":{"$ne":null}}' \
  --fields callType,latencyMs,promptTokens,completionTokens --out ai_call_logs.jsonl
python -I scripts/ai/latency_regression.py ai_call_logs.jsonl
```

호출 종류별로 표본 수, 지연 p50/p95, `지연 = 절편 + 기울기 x 출력토큰` 회귀와 R²를 출력한다.
(스크립트 계산은 정답을 아는 합성 데이터로 검증했다: 지연 = 800ms + 40ms/토큰 → 기울기 40.0, R² 0.99.)

읽을 때 주의:
- 표본이 30건 미만이면 R²가 우연히 높게 나올 수 있다. 스크립트가 "표본 부족"으로 표시한다.
- 상관은 인과가 아니다. 출력이 긴 요청이 프롬프트도 길 수 있으니 `promptTokens`와 함께 본다.
- 운영 `ai_call_logs`에는 이 계측이 배포된 이후의 문서만 값이 있다.

## 결과에 따라 할 일 (측정 후 결정)

| 분석 결과 | 줄일 곳 |
|---|---|
| 지연이 출력 토큰에 비례(R² 높음) | 출력량을 줄이는 프롬프트·출력 형식 조정 (예: 설명 길이 제한) |
| 지연이 프롬프트 토큰에 비례 | 입력을 줄임 (과거 기록 전체 대신 최근 N건) |
| 비례하지 않고 p95만 튐 | 타임아웃·재시도 정책, 대체 응답 |
| 같은 입력이 반복 | 동일 입력 캐시 |

### 측정 결과

| 호출 종류 | n | 지연 p50 / p95 | 기울기(ms/출력토큰) | R² |
|---|---|---|---|---|
| ACTIVITY_RECOMMEND | [ ] | [ ] / [ ] | [ ] | [ ] |
| HOBBY_CARD | [ ] | [ ] / [ ] | [ ] | [ ] |
| USER_SUMMARY | [ ] | [ ] / [ ] | [ ] | [ ] |
| SIMPLE_RECOMMEND | [ ] | [ ] / [ ] | [ ] | [ ] |

## 테스트

| 테스트 | 검증 |
|---|---|
| `AiCallMetricsAdvisorTest` | 성공·실패 시 지연과 토큰, 토큰 없는 응답, 이전 호출 값 비움, Micrometer 지표 |
| `AiCallLogServiceTest` | 저장 시 지표 부착, 지연만 있는 경우, 저장 실패해도 값 비움, 지표 없는 경우 |
