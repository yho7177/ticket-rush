// 지속 부하(4단계): 예매·결제·환불·취소·이탈을 섞어 RATE건/초로 DURATION 동안 흘린다.
//   docker compose --profile load run --rm --no-deps k6 run /scripts/sustained.js
//   -e RATE=15 -e DURATION=10m -e STOCK=3000 -e RESULT_FILE=results/x.json
// 한 반복 = 회원 한 명. 예매에 성공하면 비율대로 행동한다:
//   결제 55% | 기한 직전 결제 5% | 결제 뒤 환불 10% | 결제 전 취소 15% | 이탈(결제 안 함 → 만료) 15%
// 기한 직전 결제는 결제 기한(PAYMENT_TIMEOUT_SEC) 언저리에 결제해서, 승인과 만료가 겹치는 경우(자동 취소)를 만든다.
// 결제의 5%는 같은 Idempotency-Key로 두 번 동시에 보낸다(따닥).
// 결제 전 취소한 회원의 절반은 새 키로 다시 예매하고 결제한다(만료·취소 뒤 재예매 허용, ADR 0018).
// 재고(STOCK)는 수요보다 적게 둬서 매진 뒤에는 환불·취소·만료로 풀린 좌석만 다시 팔린다.
// 끝난 뒤의 검증(verify.sql, verify-payments.sql, Redis, PG CSV)은 run-sustained.ps1이 한다.
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, JSON_HEADERS, MEMBER_ID_FROM, MEMBER_COUNT, createEventOnSale } from './lib/config.js';

const RATE = Number(__ENV.RATE || 15);
const DURATION = __ENV.DURATION || '10m';
const STOCK = Number(__ENV.STOCK || 3000);
const PAYMENT_TIMEOUT_SEC = Number(__ENV.PAYMENT_TIMEOUT_SEC || 60);

const durationSec = (() => {
  const m = DURATION.match(/^(\d+)(s|m)$/);
  if (!m) throw new Error(`DURATION 형식은 30s, 10m: ${DURATION}`);
  return Number(m[1]) * (m[2] === 'm' ? 60 : 1);
})();
if (RATE * durationSec > MEMBER_COUNT) {
  throw new Error(`반복 수(${RATE * durationSec})가 회원 수(${MEMBER_COUNT})보다 많다`);
}

// 단계별 결과 코드. 요약에 나오게 하려면 카운터를 코드마다 따로 만들어야 한다(lib/config.js 참고)
const CODES = {
  reserve: ['CREATED', 'SOLD_OUT', 'ALREADY_RESERVED'],
  pay: ['APPROVED', 'READY', 'PAYMENT_DECLINED', 'REPLAYED', 'REQUEST_IN_PROGRESS', 'PAYMENT_IN_PROGRESS',
    'RESERVATION_EXPIRED', 'PAYMENT_CANCELLED_EXPIRED', 'ALREADY_PAID'],
  // 결제 하나의 최종 결과(재시도·조회 뒤)
  settle: ['CONFIRMED', 'DECLINED', 'UNRESOLVED'],
  refund: ['REFUNDED', 'PG_UNAVAILABLE', 'PAYMENT_NOT_REFUNDABLE'],
  cancel: ['CANCELLED', 'PAYMENT_IN_PROGRESS', 'RESERVATION_NOT_CANCELLABLE'],
  rebook: ['CREATED', 'SOLD_OUT', 'ALREADY_RESERVED', 'REQUEST_IN_PROGRESS'],
  action: ['PAY', 'LATE_PAY', 'PAY_REFUND', 'CANCEL', 'ABANDON'],
};
const counters = {};
for (const [step, codes] of Object.entries(CODES)) {
  counters[step] = {};
  for (const code of [...codes, 'OTHER']) counters[step][code] = new Counter(`${step}_${code.toLowerCase()}`);
}

function count(step, code, detail) {
  const known = CODES[step].includes(code) ? code : 'OTHER';
  counters[step][known].add(1, { detail: detail || code });
  return known;
}

function codeOf(res) {
  try {
    const body = res.json();
    if (body && body.code) return body.code;
    if (body && body.status && res.status < 300) return body.status;
  } catch (e) {
    // JSON이 아님
  }
  return `HTTP_${res.status}`;
}

http.setResponseCallback(http.expectedStatuses(200, 201, 202, 402, 409));

export const options = {
  scenarios: {
    sustained: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: RATE * 20, maxVUs: RATE * (PAYMENT_TIMEOUT_SEC + 30), gracefulStop: `${PAYMENT_TIMEOUT_SEC + 60}s`,
    },
  },
  setupTimeout: '60s',
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_req_duration{name:reserve}': ['max>=0'],
    'http_req_duration{name:pay}': ['max>=0'],
    'http_req_duration{name:refund}': ['max>=0'],
    'http_req_duration{name:cancel}': ['max>=0'],
  },
};

export function setup() {
  return createEventOnSale(`sustained ${RATE}/s ${DURATION} stock ${STOCK}`, STOCK);
}

function headers(memberId, key) {
  const h = { ...JSON_HEADERS, 'X-Member-Id': String(memberId) };
  if (key) h['Idempotency-Key'] = key;
  return h;
}

function pay(memberId, reservationId, attempt) {
  const url = `${BASE_URL}/api/reservations/${reservationId}/payments`;
  const params = { headers: headers(memberId, `pay-${reservationId}-${attempt}`), tags: { name: 'pay' }, timeout: '30s' };
  let responses;
  if (Math.random() < 0.05) {
    responses = http.batch([['POST', url, null, params], ['POST', url, null, params]]);
  } else {
    responses = [http.post(url, null, params)];
  }
  let outcome = null;
  for (const res of responses) {
    const code = res.headers['Idempotent-Replayed'] ? 'REPLAYED' : codeOf(res);
    count('pay', code);
    // 따닥의 두 응답 중 결과를 알려 주는 쪽을 쓴다
    if (code !== 'REQUEST_IN_PROGRESS' && (outcome === null || outcome === 'REPLAYED')) {
      outcome = code === 'REPLAYED' ? codeOf(res) : code;
    }
  }
  return outcome || 'REQUEST_IN_PROGRESS';
}

/** 결제를 끝까지 본다: 거절이면 한 번 더, 결과를 모르면(READY) 조회. CONFIRMED면 결제 id를 돌려준다. */
function payUntilSettled(memberId, reservationId) {
  for (let attempt = 1; attempt <= 2; attempt++) {
    const outcome = pay(memberId, reservationId, attempt);
    if (outcome === 'PAYMENT_DECLINED') {
      sleep(0.5);
      continue;
    }
    let status = outcome;
    for (let i = 0; i < 10 && (status === 'READY' || status === 'REQUEST_IN_PROGRESS' || status === 'PAYMENT_IN_PROGRESS'); i++) {
      sleep(1);
      const res = http.get(`${BASE_URL}/api/reservations/${reservationId}/payment`,
        { headers: headers(memberId), tags: { name: 'payment-status' } });
      status = codeOf(res);
      if (status === 'APPROVED') {
        count('settle', 'CONFIRMED');
        return res.json('paymentId');
      }
    }
    if (status === 'APPROVED') {
      // 처음 응답에서 승인: 결제 id는 조회로 얻는다(따닥 응답이 섞일 수 있어서)
      const res = http.get(`${BASE_URL}/api/reservations/${reservationId}/payment`,
        { headers: headers(memberId), tags: { name: 'payment-status' } });
      count('settle', 'CONFIRMED');
      return res.json('paymentId');
    }
    count('settle', status === 'READY' ? 'UNRESOLVED' : 'OTHER', status);
    return null;
  }
  count('settle', 'DECLINED');
  return null;
}

function reserve(data, memberId, key) {
  return http.post(
    `${BASE_URL}/api/events/${data.eventId}/reservations`,
    JSON.stringify({ ticketGradeId: data.gradeId, quantity: 1 }),
    { headers: headers(memberId, key), tags: { name: 'reserve' }, timeout: '30s' },
  );
}

export default function (data) {
  const memberId = MEMBER_ID_FROM + exec.scenario.iterationInTest;
  const res = reserve(data, memberId, `reserve-${data.eventId}-${memberId}`);
  const reserved = count('reserve', res.status === 201 ? 'CREATED' : codeOf(res));
  if (reserved !== 'CREATED') return;
  const reservationId = res.json('reservationId');

  const roll = Math.random();
  const action = roll < 0.55 ? 'PAY' : roll < 0.6 ? 'LATE_PAY' : roll < 0.7 ? 'PAY_REFUND' : roll < 0.85 ? 'CANCEL' : 'ABANDON';
  count('action', action);
  if (action === 'LATE_PAY') {
    sleep(PAYMENT_TIMEOUT_SEC - 1.5 + Math.random() * 1.5); // 기한 1.5초 전 ~ 기한
  } else {
    sleep(0.5 + Math.random() * 2.5); // 결제 수단 고르는 시간
  }

  if (action === 'ABANDON') return;
  if (action === 'CANCEL') {
    const c = http.del(`${BASE_URL}/api/reservations/${reservationId}`, null,
      { headers: headers(memberId, `cancel-${reservationId}`), tags: { name: 'cancel' } });
    const cancelled = count('cancel', c.status === 200 ? 'CANCELLED' : codeOf(c));
    if (cancelled === 'CANCELLED' && Math.random() < 0.5) {
      sleep(1 + Math.random() * 2);
      const again = reserve(data, memberId, `rebook-${data.eventId}-${memberId}`);
      if (count('rebook', again.status === 201 ? 'CREATED' : codeOf(again)) === 'CREATED') {
        payUntilSettled(memberId, again.json('reservationId'));
      }
    }
    return;
  }
  const paymentId = payUntilSettled(memberId, reservationId);
  if (action === 'PAY_REFUND' && paymentId) {
    sleep(1 + Math.random() * 3);
    const r = http.post(`${BASE_URL}/api/payments/${paymentId}/refunds`, JSON.stringify({ reason: 'load-test' }),
      { headers: headers(memberId, `refund-${paymentId}`), tags: { name: 'refund' }, timeout: '30s' });
    count('refund', r.status === 201 ? 'REFUNDED' : codeOf(r));
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const results = {};
  for (const [step, codes] of Object.entries(CODES)) {
    results[step] = {};
    for (const code of [...codes, 'OTHER']) {
      const metric = m[`${step}_${code.toLowerCase()}`];
      if (metric && metric.values.count > 0) results[step][code] = metric.values.count;
    }
  }
  const latency = {};
  for (const name of ['reserve', 'pay', 'refund', 'cancel']) {
    const t = m[`http_req_duration{name:${name}}`];
    if (t) latency[name] = { p95: Math.round(t.values['p(95)']), p99: Math.round(t.values['p(99)']), max: Math.round(t.values.max) };
  }
  const summary = {
    eventId: data.setup_data ? data.setup_data.eventId : null,
    gradeId: data.setup_data ? data.setup_data.gradeId : null,
    rate: RATE, duration: DURATION, stock: STOCK,
    iterations: m.iterations ? m.iterations.values.count : 0,
    droppedIterations: m.dropped_iterations ? m.dropped_iterations.values.count : 0,
    httpFailedRate: m.http_req_failed ? m.http_req_failed.values.rate : null,
    results, latencyMs: latency,
  };
  const out = { stdout: JSON.stringify(summary, null, 2) + '\n' };
  if (__ENV.RESULT_FILE) out[`/scripts/${__ENV.RESULT_FILE}`] = JSON.stringify(summary, null, 2);
  return out;
}
