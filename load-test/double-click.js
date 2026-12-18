// 따닥 요청: 회원 VUS명이 각자 같은 Idempotency-Key로 SAME번, 다른 키로 OTHER번을 한꺼번에 보낸다.
// 기대: 회원마다 새 예매는 정확히 1건. 같은 키 → 처음 결과(200) 또는 처리 중(409 REQUEST_IN_PROGRESS),
//       다른 키 → 409 ALREADY_RESERVED 또는 REQUEST_IN_PROGRESS.
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, JSON_HEADERS, MEMBER_ID_FROM, createEventOnSale, resultOf, resultCounters, countResult, collectCounts } from './lib/config.js';

const VUS = Number(__ENV.VUS || 500);
const SAME = Number(__ENV.SAME || 3);
const OTHER = Number(__ENV.OTHER || 3);

const sameResults = resultCounters('dc_same');
const otherResults = resultCounters('dc_other');
const violations = new Counter('double_click_violations');

http.setResponseCallback(http.expectedStatuses(200, 201, 409));

export const options = {
  scenarios: {
    double_click: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '2m' },
  },
  // 위반이 한 건이라도 있으면 k6가 실패 코드로 끝난다
  thresholds: { double_click_violations: ['count==0'], checks: ['rate==1'] },
};

export function setup() {
  // 재고는 넉넉하게: 매진이 아니라 중복만 본다
  return createEventOnSale(`double-click ${VUS}`, VUS * 2);
}

export default function (data) {
  const memberId = MEMBER_ID_FROM + __VU - 1;
  const url = `${BASE_URL}/api/events/${data.eventId}/reservations`;
  const body = JSON.stringify({ ticketGradeId: data.gradeId, quantity: 1 });
  const sameKey = `dc-${data.eventId}-${memberId}`;
  const requests = [];
  for (let i = 0; i < SAME + OTHER; i++) {
    const key = i < SAME ? sameKey : `${sameKey}-other-${i}`;
    requests.push({
      method: 'POST', url, body,
      params: { headers: { ...JSON_HEADERS, 'X-Member-Id': String(memberId), 'Idempotency-Key': key }, timeout: '60s' },
    });
  }
  const responses = http.batch(requests);

  const created = responses.filter((r) => r.status === 201);
  const sameKeyOk = responses.slice(0, SAME).every((r) =>
    ['CREATED', 'REPLAYED', 'REQUEST_IN_PROGRESS', 'ALREADY_RESERVED'].includes(resultOf(r)));
  const otherKeyOk = responses.slice(SAME).every((r) =>
    ['CREATED', 'ALREADY_RESERVED', 'REQUEST_IN_PROGRESS'].includes(resultOf(r)));
  // 재전달(200)은 처음 만든 예매와 같은 id여야 한다
  const firstId = created.length === 1 ? created[0].json('reservationId') : null;
  const replayOk = responses.filter((r) => r.status === 200).every((r) => r.json('reservationId') === firstId);

  responses.forEach((r, i) => countResult(i < SAME ? sameResults : otherResults, resultOf(r)));
  const ok = check(null, {
    '회원당 새 예매 1건': () => created.length === 1,
    '같은 키 응답이 허용 범위': () => sameKeyOk,
    '다른 키 응답이 허용 범위': () => otherKeyOk,
    '재전달은 처음 예매와 같은 id': () => replayOk,
  });
  if (!ok) violations.add(1);
}

export function handleSummary(data) {
  const byKey = { same: collectCounts(data.metrics, 'dc_same'), other: collectCounts(data.metrics, 'dc_other') };
  const summary = {
    script: 'double-click',
    strategy: __ENV.STRATEGY || 'unknown',
    members: VUS,
    sameKeyRequestsPerMember: SAME,
    otherKeyRequestsPerMember: OTHER,
    eventId: data.setup_data.eventId,
    gradeId: data.setup_data.gradeId,
    results: byKey,
    violations: data.metrics.double_click_violations ? data.metrics.double_click_violations.values.count : 0,
  };
  const out = { stdout: JSON.stringify(summary, null, 2) + '\n' };
  if (__ENV.RESULT_FILE) out[`/scripts/${__ENV.RESULT_FILE}`] = JSON.stringify(summary, null, 2);
  return out;
}
