# 푸시 묶음(coalescing) 설계와 측정

같은 기록에 반응이 연달아 달리면 푸시를 건건이 보내지 않고, 윈도우(60초) 안의 반응을 묶어 한 번에 보낸다.
알림 피로를 줄이고, RabbitMQ로 들어가는 메시지 수 자체를 줄인다(첫 장애의 원인이 알림 급증에 의한
브로커 메모리 고갈이었다).

> 이 문서의 "측정 결과" 표는 **아직 비어 있다.** 구현과 단위·슬라이스 테스트까지 끝났고, 부하 측정은
> 측정 스택(`docker-compose.perf.yml`)에서 아래 절차로 돌려 채운다. 측정 전에는 감소율을 적지 않는다.

## 동작

같은 (수신자, 기록) 그룹마다 윈도우 60초를 둔다.

| 상황 | 동작 |
|---|---|
| 윈도우의 첫 반응 | **즉시 발송** (선행 행). 단건은 이전과 똑같이 바로 간다. |
| 윈도우 안의 이후 반응 | **후행 행 하나로 합산**. 윈도우가 끝난 뒤(+여유 3초) 한 번 발송: "○○님 외 N명이 내 기록에 반응을 남겼어요." |
| 윈도우가 끝난 뒤의 반응 | 다시 선행 행 (새 윈도우) |

그래서 같은 (수신자, 기록)은 윈도우당 푸시가 **최대 2건**이다. 인앱 알림(MongoDB)은 반응마다 그대로 남고
묶이는 것은 푸시뿐이다.

```
반응 → [알림 저장(Mongo) + Outbox 행(묶음)] → 릴레이 → RabbitMQ → 컨슈머 → FCM
                    ↑ 여기서 N건을 1건으로 합친다   (이후 구간은 그대로)
```

## 왜 Redis나 RabbitMQ가 아니라 outbox인가

| 후보 | 문제 |
|---|---|
| Redis 집계 키 | Redis는 무영속(설계 문서 §6)이다. 모으는 도중 재시작되면 보낼 푸시가 사라진다. |
| RabbitMQ TTL + DLX / 지연 플러그인 | 지연만 줄 뿐 메시지를 **합치지 못한다.** 지연된 메시지는 브로커 메모리에 쌓이는데, 파드는 limit 256Mi·워터마크 150Mi다. |
| 컨슈머에서 모아 발송 | 이미 ack한 메시지는 재시작에 사라진다. 상태를 어딘가에 따로 저장해야 한다. |
| **outbox 단계 (채택)** | 이미 MySQL이라 재시작에도 남는다. 릴레이의 `FOR UPDATE` 중복 방지를 그대로 쓴다. 합쳐진 뒤 브로커로 가므로 브로커 유입량이 준다. |

## 구현 요점

- `notification_outbox`에 `group_key`, `batch_key`(유니크), `dispatch_after`, `merged_count` 추가 (`V4__outbox_push_coalescing.sql`).
- 후행 합산은 `INSERT ... ON DUPLICATE KEY UPDATE merged_count = merged_count + 1` 한 문장이다.
  조회 후 갱신은 쓰지 않았다: 없는 행을 `FOR UPDATE`로 조회하면 InnoDB 갭 락이 걸려, 같은 그룹에 동시에
  반응이 들어올 때 서로의 INSERT를 막아 데드락이 날 수 있다.
- 릴레이는 `dispatch_after`가 null이거나 지난 PENDING 행만 읽는다.
- 컨슈머의 중복 방지 키(`notificationId`)는 그대로다. 묶음 행의 알림 id는 윈도우 안 첫 반응의 것이다.

## 알려진 한계 (의도한 트레이드오프)

- **같은 그룹의 첫 반응 둘이 동시에 들어오면** 둘 다 선행 행이 되어 푸시가 1건 더 나갈 수 있다.
  푸시가 사라지는 방향이 아니라 하나 더 가는 방향이라 허용했다.
- 후행 행은 윈도우 종료 **3초 뒤**에 나간다. 윈도우 끝 직전에 시작한 반응 트랜잭션이, 이미 발행된 행에
  합산되어 그 반응의 푸시가 사라지는 경계 경쟁을 막기 위한 여유다.
- 묶음 푸시의 "○○님"은 윈도우 안 첫 반응의 발신자다. 마지막 반응자가 아니다.
- 아직 묶인 후행 행이 있는 동안 서버가 죽어도 행은 MySQL에 남아 있어, 재기동 후 시각이 되면 나간다.

## 측정

기존 시나리오는 반응을 기록 1,000건에 흩뿌려 같은 (수신자, 기록) 쌍이 거의 겹치지 않는다. 묶음 효과를
보려면 소수의 기록에 반응이 몰리는 시나리오가 필요하다: `scripts/k6/notification-coalescing-hot-record.js`.

같은 스크립트를 **변경 전 코드(기준선)와 변경 후 코드**에서 한 번씩 돌려 outbox 행 수를 비교한다.

```bash
# 측정 스택
docker compose -f docker-compose.perf.yml up -d

# 앱 기동 (measure 프로파일, 알림 발송은 측정용 어댑터)
java -jar build/libs/ForDay-0.0.1-SNAPSHOT.jar --spring.profiles.active=measure --measure.outbox.target=direct

# 실행 직전: 카운터 초기화 (측정 DB는 시드 상태로 되돌리거나 RUN_SEED를 바꾼다)
curl -X POST http://localhost:8080/measure/notification/reset

RATE=50 DURATION=60s HOT_RECORDS=5 k6 run \
  --summary-export=docs/perf/results/coalescing-hot-record.json \
  scripts/k6/notification-coalescing-hot-record.js

# 실행 직후: "이번실행_아웃박스_생성행수"와 유실·중복을 읽는다
curl http://localhost:8080/measure/notification/stats
```

읽을 값과 기록 위치:

| 항목 | 출처 |
|---|---|
| 처리된 반응 수 | k6 `coalescing_success` 카운터 |
| outbox 행 수 | stats `이번실행_아웃박스_생성행수` |
| 유실 / 중복 | stats `유실_건수`, `중복발송_건수` (묶음 후에도 0이어야 한다) |

### 측정 결과

| 코드 | 조건 | 반응 수 | outbox 행 수 | 푸시 발송 수 | 유실 | 중복 |
|---|---|---|---|---|---|---|
| 변경 전 | RATE=[ ], HOT_RECORDS=[ ], [ ]s | [ ] | [ ] | [ ] | [ ] | [ ] |
| 변경 후 | 동일 | [ ] | [ ] | [ ] | [ ] | [ ] |

감소율 = 1 − (변경 후 행 수 / 변경 전 행 수) = **[ ]%** — *이 시나리오 조건에 한정된 값이다.*

## 테스트

| 테스트 | 범위 | 필요 환경 |
|---|---|---|
| `NotificationOutboxEnqueuerTest` | 선행/후행 판정, 합산 SQL, 발행 대상 조회 | H2만 (`@DataJpaTest`) |
| `NotificationOutboxItemPublisherTest` | 묶음 행의 문구, 단건 행은 불변 | 없음 (Mockito) |
| `NotificationCoalescingTest` | 실제 릴레이를 거친 선행 즉시·후행 지연 발행 | Redis, MongoDB |
| `MigrationVerificationTest` | V4 컬럼·기본값·유니크 인덱스 | 실제 MySQL (`migrationTest`) |
