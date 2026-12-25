import http from 'k6/http';
import { check, fail } from 'k6';
import execution from 'k6/execution';
import { Counter } from 'k6/metrics';
import { setupGuestTokens, BASE_URL } from './common.js';

/**
 * #429 AI 호출 트랜잭션 분리 - 1단계(현재 구조) 재현 / 2단계(분리 후) 재측정 공용 스크립트.
 *
 * 세 시나리오를 동시에 건다. 목적은 "LLM이 느려지면 LLM과 무관한 API까지 느려지는가"를 보는 것이라
 * LLM을 부르는 경로 둘과, 부르지 않는 가벼운 DB 조회 하나를 같은 시간대에 섞는다.
 *
 *   home_cold        GET  /api/v2/hobbies/home             요약 캐시 미스 -> LLM 호출 (readOnly 트랜잭션 안)
 *   record_complete  POST /hobbies/activities/{id}/record  스티커 완주 -> 취미 카드 LLM 호출 (쓰기 트랜잭션 안)
 *   light_db         GET  /api/v2/hobbies/setting          LLM 무관 DB 조회 - 피해 정도를 재는 지표
 *
 * 알림 측정과 같은 원칙: 도착률을 고정한다(constant-arrival-rate). VU 고정이면 서버가 느려질 때
 * 요청도 같이 줄어서 고갈이 가려진다. 고정 조건(Tomcat 200, Hikari 10, 부하, 대상 데이터)은 1단계와
 * 2단계에서 똑같아야 하므로 이 스크립트의 기본값을 바꾸면 두 단계를 다시 측정해야 한다.
 *
 * 유저 풀: 한 유저는 한 번만 쓴다. 홈 요약은 한 번 만들면 7일 캐시되고, 완주는 한 번만 가능하기 때문이다.
 *   [0, HOME_N)                홈 전용 (콜드 미스)
 *   [HOME_N, HOME_N+REC_N)     완주 기록 전용
 *   마지막 2명                 setup 사전 점검 전용 (하네스가 실제로 LLM 경로를 타는지 확인)
 * 필요 인원 = (HOME_RATE + RECORD_RATE) x DURATION_SEC + 2. 모자라면 setup에서 중단한다.
 *
 * 환경변수 (기본값은 1단계 기준)
 *   USER_COUNT       측정 유저 수. 서버를 --measure.seed.user-count=N, record-count=5N 으로 시드할 것 (기본 1000)
 *   HOME_RATE        홈 도착률/초 (10)
 *   RECORD_RATE      완주 기록 도착률/초 (5)
 *   LIGHT_RATE       무관 조회 도착률/초 (20)
 *   DURATION_SEC     부하 시간 (60)
 *   LLM_LATENCY_MS   가짜 LLM 지연 (2000)
 *   LLM_FAIL_RATE    가짜 LLM 실패율 0.0~1.0 (0)
 *
 * 실행 (지연 2초):
 *   USER_COUNT=1000 LLM_LATENCY_MS=2000 k6 run \
 *     --summary-export=docs/perf/results/ai-tx-stage1-latency2s.json scripts/k6/ai-call-stage1.js
 */
const USER_COUNT = parseInt(__ENV.USER_COUNT || '1000', 10);
const HOME_RATE = parseInt(__ENV.HOME_RATE || '10', 10);
const RECORD_RATE = parseInt(__ENV.RECORD_RATE || '5', 10);
const LIGHT_RATE = parseInt(__ENV.LIGHT_RATE || '20', 10);
const DURATION_SEC = parseInt(__ENV.DURATION_SEC || '60', 10);
const LLM_LATENCY_MS = parseInt(__ENV.LLM_LATENCY_MS || '2000', 10);
const LLM_FAIL_RATE = parseFloat(__ENV.LLM_FAIL_RATE || '0');

const HOME_N = HOME_RATE * DURATION_SEC;
const REC_N = RECORD_RATE * DURATION_SEC;
const HOME_BASE = 0;
const REC_BASE = HOME_N;
const PRECHECK_HOME_USER = USER_COUNT - 1;
const PRECHECK_RECORD_USER = USER_COUNT - 2;

const REQ_TIMEOUT = '60s';

// scenario 태그별 서브메트릭을 summary-export에 내보내려면 임계값이 하나라도 걸려 있어야 한다.
// max>=0은 항상 참이라 합격/불합격에는 영향이 없다.
export const options = {
  setupTimeout: '600s',
  scenarios: {
    home_cold: {
      executor: 'constant-arrival-rate',
      exec: 'homeCold',
      rate: HOME_RATE,
      timeUnit: '1s',
      duration: `${DURATION_SEC}s`,
      preAllocatedVUs: 50,
      maxVUs: 1000,
    },
    record_complete: {
      executor: 'constant-arrival-rate',
      exec: 'recordComplete',
      rate: RECORD_RATE,
      timeUnit: '1s',
      duration: `${DURATION_SEC}s`,
      preAllocatedVUs: 30,
      maxVUs: 1000,
    },
    light_db: {
      executor: 'constant-arrival-rate',
      exec: 'lightDb',
      rate: LIGHT_RATE,
      timeUnit: '1s',
      duration: `${DURATION_SEC}s`,
      preAllocatedVUs: 30,
      maxVUs: 1000,
    },
  },
  thresholds: {
    'http_req_duration{scenario:home_cold}': ['max>=0'],
    'http_req_duration{scenario:record_complete}': ['max>=0'],
    'http_req_duration{scenario:light_db}': ['max>=0'],
    'http_req_failed{scenario:home_cold}': ['rate>=0'],
    'http_req_failed{scenario:record_complete}': ['rate>=0'],
    'http_req_failed{scenario:light_db}': ['rate>=0'],
  },
};

const homeOk = new Counter('home_ok');
const homeError = new Counter('home_error');
const recordOk = new Counter('record_ok');
// AI_SERVICE_ERROR(502): 취미 카드 생성 실패가 기록 API 실패로 번진 건수. 이 실험의 핵심 지표다.
const recordAiError = new Counter('record_ai_service_error');
const recordOtherError = new Counter('record_other_error');
const lightOk = new Counter('light_ok');
const lightError = new Counter('light_error');

function authHeaders(token) {
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` };
}

// 서버의 GlobalResponseAdvice가 모든 2xx 응답을 {status, success, data}로 감싼다 - 본문은 data 안에 있다.
function postForm(path) {
  const res = http.post(`${BASE_URL}${path}`, null, { tags: { name: path } });
  if (res.status !== 200) {
    fail(`${path} 실패: ${res.status} ${res.body}`);
  }
  return res.json('data');
}

function aiStats() {
  const res = http.get(`${BASE_URL}/measure/ai/stats`);
  if (res.status !== 200) {
    fail(`/measure/ai/stats 실패: ${res.status} ${res.body} - measure 프로파일로 기동했는가?`);
  }
  return res.json('data');
}

function homeRequest(token) {
  return http.get(`${BASE_URL}/api/v2/hobbies/home`, {
    headers: authHeaders(token), timeout: REQ_TIMEOUT, tags: { name: 'home' },
  });
}

function recordRequest(token, activityId) {
  return http.post(
      `${BASE_URL}/hobbies/activities/${activityId}/record`,
      JSON.stringify({ sticker: '🔥', memo: '측정용 완주 기록', visibility: 'PUBLIC' }),
      { headers: authHeaders(token), timeout: REQ_TIMEOUT, tags: { name: 'record' } }
  );
}

export function setup() {
  if ((HOME_RATE + RECORD_RATE) * DURATION_SEC + 2 > USER_COUNT) {
    fail(`유저가 모자랍니다: 필요 ${(HOME_RATE + RECORD_RATE) * DURATION_SEC + 2}명 > USER_COUNT ${USER_COUNT}. ` +
        '서버를 --measure.seed.user-count 로 더 크게 시드하고 USER_COUNT도 맞추세요.');
  }

  const tokens = setupGuestTokens();

  const targetsRes = http.get(`${BASE_URL}/measure/ai/targets`);
  if (targetsRes.status !== 200) {
    fail(`/measure/ai/targets 실패: ${targetsRes.status} - measure 프로파일로 기동했는가?`);
  }
  const rows = targetsRes.json('data');
  if (rows.length < USER_COUNT) {
    fail(`서버에 시드된 측정 유저가 ${rows.length}명뿐입니다(필요 ${USER_COUNT}). ` +
        '새 DB로 --measure.seed.user-count/record-count 를 올려 기동하세요(이미 시드된 DB는 다시 시드되지 않습니다).');
  }
  // rows[i] = measure_user_{i+1}. 토큰 배열 위치와 같다.
  const activityIds = rows.map((r) => r.activityId);

  // ---- 사전 점검: 지연 0, 실패 0으로 두고 두 경로가 실제로 가짜 LLM을 부르는지 확인한다.
  // 홈 API는 기록이 5건 미만이거나 요약 캐시가 있으면 LLM을 건너뛰고, 완주 기록은 장전이 안 되어
  // 있으면 카드 생성을 건너뛴다. 그런 채로 부하를 걸면 "LLM이 느려도 문제없다"는 거짓 결과가 나온다.
  postForm('/measure/ai/config?latencyMs=0&failRate=0');
  postForm('/measure/ai/reset');

  let before = aiStats()['가짜_LLM']['호출수'];
  const homeRes = homeRequest(tokens[PRECHECK_HOME_USER]);
  let after = aiStats()['가짜_LLM']['호출수'];
  if (homeRes.status !== 200 || after - before !== 1) {
    fail(`사전 점검 실패(홈): status=${homeRes.status}, LLM 호출 증가=${after - before} (기대 1). ` +
        '홈 API가 LLM 요약 경로를 타지 않습니다 - 시드/reset 상태를 확인하세요.');
  }

  before = after;
  const recRes = recordRequest(tokens[PRECHECK_RECORD_USER], activityIds[PRECHECK_RECORD_USER]);
  after = aiStats()['가짜_LLM']['호출수'];
  if (recRes.status !== 200 || after - before !== 1) {
    fail(`사전 점검 실패(완주 기록): status=${recRes.status} body=${recRes.body}, LLM 호출 증가=${after - before} (기대 1). ` +
        '완주 장전 상태(65/66)나 오늘 기록 키를 확인하세요.');
  }

  // ---- 본 측정 조건으로 되돌리고 상태를 초기화한다.
  postForm(`/measure/ai/config?latencyMs=${LLM_LATENCY_MS}&failRate=${LLM_FAIL_RATE}`);
  postForm('/measure/ai/reset');

  console.log(`[setup] 사전 점검 통과. 조건: LLM 지연 ${LLM_LATENCY_MS}ms, 실패율 ${LLM_FAIL_RATE}, ` +
      `홈 ${HOME_RATE}/s, 완주 ${RECORD_RATE}/s, 무관 ${LIGHT_RATE}/s, ${DURATION_SEC}초`);
  return { tokens, activityIds };
}

export function homeCold(data) {
  const i = HOME_BASE + execution.scenario.iterationInTest;
  const res = homeRequest(data.tokens[i]);
  if (res.status === 200) {
    homeOk.add(1);
  } else {
    homeError.add(1);
  }
  check(res, { 'home 2xx': (r) => r.status === 200 });
}

export function recordComplete(data) {
  const i = REC_BASE + execution.scenario.iterationInTest;
  const res = recordRequest(data.tokens[i], data.activityIds[i]);
  if (res.status === 200 || res.status === 201) {
    recordOk.add(1);
  } else if (res.status === 502 && String(res.body).includes('AI_SERVICE_ERROR')) {
    recordAiError.add(1);
  } else {
    recordOtherError.add(1);
  }
  check(res, { 'record 2xx': (r) => r.status === 200 || r.status === 201 });
}

export function lightDb(data) {
  const i = execution.scenario.iterationInTest % data.tokens.length;
  const res = http.get(`${BASE_URL}/api/v2/hobbies/setting`, {
    headers: authHeaders(data.tokens[i]), timeout: REQ_TIMEOUT, tags: { name: 'light' },
  });
  if (res.status === 200) {
    lightOk.add(1);
  } else {
    lightError.add(1);
  }
  check(res, { 'light 2xx': (r) => r.status === 200 });
}

export function teardown() {
  // 부하 직후 상태. 완주 "성공 응답 수"(record_ok)와 DB 확정 수를 대조하기 위해 로그에 남긴다.
  console.log(`[teardown] /measure/ai/stats = ${JSON.stringify(aiStats())}`);
}
