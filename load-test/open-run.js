// 판매 시작 순간의 몰림: 가상 사용자 VUS명이 재고 STOCK장에 동시에 1번씩 예매한다.
//   docker compose --profile load run --rm --no-deps k6 run /scripts/open-run.js
//   -e VUS=10000 -e STOCK=1000 -e RESULT_FILE=results/x.json
// per-vu-iterations는 VU를 전부 초기화한 뒤 한꺼번에 출발시키므로 "오픈 순간"과 같다.
import http from 'k6/http';
import { Trend } from 'k6/metrics';
import { BASE_URL, JSON_HEADERS, MEMBER_ID_FROM, MEMBER_COUNT, createEventOnSale, resultOf, resultCounters, countResult, collectCounts } from './lib/config.js';

const VUS = Number(__ENV.VUS || 10000);
const STOCK = Number(__ENV.STOCK || 1000);

if (VUS > MEMBER_COUNT) {
  throw new Error(`VUS(${VUS})가 회원 수(${MEMBER_COUNT})보다 많다`);
}

const results = resultCounters('reserve');
// 판매 시작부터 각 응답까지의 시간(ms). 예매 성공만 따로 모아 "매진까지 걸린 시간"을 낸다
const sinceOpen = new Trend('reserve_since_open', true);
const successSinceOpen = new Trend('reserve_success_since_open', true);

http.setResponseCallback(http.expectedStatuses(200, 201, 409));

export const options = {
  scenarios: {
    open_run: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '5m' },
  },
  setupTimeout: '60s',
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  // name 태그별 하위 지표를 요약에 넣기 위한 형식적인 임계값
  thresholds: { 'http_req_duration{name:reserve}': ['max>=0'] },
};

export function setup() {
  const event = createEventOnSale(`open-run ${VUS}x${STOCK}`, STOCK);
  // 모든 VU가 같은 기준 시각을 쓰도록 "판매 시작"을 setup 끝 시각으로 둔다
  return { ...event, openedAt: Date.now() };
}

export default function (data) {
  const memberId = MEMBER_ID_FROM + __VU - 1;
  const res = http.post(
    `${BASE_URL}/api/events/${data.eventId}/reservations`,
    JSON.stringify({ ticketGradeId: data.gradeId, quantity: 1 }),
    {
      headers: { ...JSON_HEADERS, 'X-Member-Id': String(memberId), 'Idempotency-Key': `open-${data.eventId}-${memberId}` },
      tags: { name: 'reserve' },
      timeout: '120s',
    },
  );
  const result = countResult(results, resultOf(res));
  const elapsed = Date.now() - data.openedAt;
  sinceOpen.add(elapsed);
  if (result === 'CREATED') successSinceOpen.add(elapsed);
}

export function handleSummary(data) {
  const m = data.metrics;
  const byResult = collectCounts(m, 'reserve');
  const lastResponseMs = m.reserve_since_open ? m.reserve_since_open.values.max : null;
  const requests = Object.values(byResult).reduce((a, b) => a + b, 0);
  const duration = m['http_req_duration{name:reserve}'].values;
  const summary = {
    script: 'open-run',
    strategy: __ENV.STRATEGY || 'unknown',
    vus: VUS,
    stock: STOCK,
    eventId: data.setup_data.eventId,
    gradeId: data.setup_data.gradeId,
    requests,
    results: byResult,
    // 오픈부터 마지막 응답까지 처리한 요청 수 / 초
    tps: lastResponseMs ? Math.round((requests / lastResponseMs) * 1000) : null,
    p95Ms: round(duration['p(95)']),
    p99Ms: round(duration['p(99)']),
    medMs: round(duration.med),
    maxMs: round(duration.max),
    // 오픈부터 마지막 예매 성공 응답까지. 다 못 팔았으면 마지막 성공까지
    soldOutMs: m.reserve_success_since_open ? round(m.reserve_success_since_open.values.max) : null,
    lastResponseMs: round(lastResponseMs),
  };
  const out = { stdout: JSON.stringify(summary, null, 2) + '\n' };
  if (__ENV.RESULT_FILE) out[`/scripts/${__ENV.RESULT_FILE}`] = JSON.stringify(summary, null, 2);
  return out;
}

function round(v) {
  return v == null ? null : Math.round(v * 10) / 10;
}
