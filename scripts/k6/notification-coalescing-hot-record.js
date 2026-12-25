import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { setupGuestTokens, makeStatusCounters, tagStatus, BASE_URL } from './common.js';

/**
 * 푸시 묶음(coalescing) 측정 - 반응이 소수의 "인기 기록"에 몰리는 시나리오.
 *
 * 기존 알림 시나리오(notification-stage34-outbox-rabbit.js)는 반응을 기록 1,000건에 흩뿌려서
 * 같은 (수신자, 기록) 쌍이 거의 겹치지 않는다. 묶음은 "같은 기록에 반응이 연달아 달릴 때"
 * 효과가 나므로, 이 스크립트는 HOT_RECORDS개의 기록에만 반응을 몰아 넣는다.
 *
 * 비교 방법 - 같은 스크립트를 두 번 돌린다.
 *   1) 묶음 도입 전 코드(기준선): outbox 행 수 == 반응 수
 *   2) 묶음 도입 후 코드: outbox 행 수 < 반응 수
 *   각 실행 직전에 `POST /measure/notification/reset`, 직후에 `GET /measure/notification/stats`를 호출해
 *   "이번실행_아웃박스_생성행수"를 읽는다. 감소율 = 1 - 후 / 전.
 *
 * 주의 - 이 감소율은 이 시나리오(HOT_RECORDS, 도착률, 지속 시간)에 한정된 값이다. 실서비스의
 * 반응 분포가 다르면 감소율도 다르다. 결과를 쓸 때 반드시 조건을 함께 적는다.
 *
 * (userId, recordId, type) 조합은 iterationInTest로 결정해 한 실행 안에서 중복이 없다.
 * 이전 실행이 DB에 남긴 반응과는 겹칠 수 있으므로(DUPLICATE_REACTION), 실행 사이에 측정 DB를
 * 시드 상태로 되돌리거나 RUN_SEED를 바꾼다. duplicate 카운터가 0이 아니면 그만큼 표본이 줄어든 것이다.
 *
 * 실행:
 *   RATE=50 DURATION=60s HOT_RECORDS=5 k6 run \
 *     --summary-export=docs/perf/results/coalescing-hot-record.json \
 *     scripts/k6/notification-coalescing-hot-record.js
 */
const RATE = parseInt(__ENV.RATE || '50', 10);
const DURATION = __ENV.DURATION || '60s';
const HOT_RECORDS = parseInt(__ENV.HOT_RECORDS || '5', 10);
const USER_COUNT = parseInt(__ENV.USER_COUNT || '200', 10);
const RUN_SEED = parseInt(__ENV.RUN_SEED || '0', 10);
const REACTION_TYPES = ['AWESOME', 'GREAT', 'AMAZING', 'FIGHTING'];

export const options = {
  scenarios: {
    hot_record_load: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 100,
      maxVUs: 500,
    },
  },
};

const counters = makeStatusCounters('coalescing');

export function setup() {
  return { tokens: setupGuestTokens() };
}

export default function (data) {
  // 전역 이터레이션 번호 n으로 (기록, 유저, 타입)을 겹치지 않게 펼친다.
  //   기록: 인기 기록 HOT_RECORDS개를 번갈아
  //   유저: 기록당 n/HOT_RECORDS번째 반응자를 순환
  //   타입: 유저를 한 바퀴 돌 때마다 다음 타입
  const n = exec.scenario.iterationInTest;
  const recordId = 1 + (n % HOT_RECORDS);
  const k = Math.floor(n / HOT_RECORDS);
  const userIndex = (k + RUN_SEED) % USER_COUNT;
  const reactionType = REACTION_TYPES[Math.floor(k / USER_COUNT) % REACTION_TYPES.length];
  const token = data.tokens[userIndex];

  const res = http.post(
      `${BASE_URL}/records/${recordId}/reaction`,
      JSON.stringify({ reactionType }),
      { headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${token}` } }
  );

  tagStatus(counters, res.status);
  check(res, { '2xx': (r) => r.status >= 200 && r.status < 300 });
}
