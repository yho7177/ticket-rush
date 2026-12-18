// 공통 설정. 값은 환경 변수로 바꾼다 (docker compose run -e VUS=2000 ...)
import http from 'k6/http';
import { Counter } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
// seed.sql이 만드는 기획사 1개와 회원 1만 명(id 1~10000)
export const ORGANIZER_ID = Number(__ENV.ORGANIZER_ID || 1);
export const MEMBER_ID_FROM = Number(__ENV.MEMBER_ID_FROM || 1);
export const MEMBER_COUNT = Number(__ENV.MEMBER_COUNT || 10000);

export const JSON_HEADERS = { 'Content-Type': 'application/json' };

/** 앱은 Asia/Seoul 기준 LocalDateTime을 받는다. k6 컨테이너는 UTC라 9시간을 더한다(서울은 서머타임이 없다). */
function seoul(offsetMillis) {
  return new Date(Date.now() + offsetMillis + 9 * 3600 * 1000).toISOString().slice(0, 19);
}

/** 판매 중인 공연(등급 1개)을 관리자 API로 만든다. Redis 재고도 이때 적재된다. */
export function createEventOnSale(title, quantity) {
  const body = {
    organizerId: ORGANIZER_ID,
    title,
    venue: 'load-test hall',
    startsAt: seoul(30 * 24 * 3600 * 1000),
    saleStartsAt: seoul(-60 * 1000),
    saleEndsAt: seoul(3600 * 1000),
    grades: [{ name: 'R', price: 100000, quantity }],
  };
  const res = http.post(`${BASE_URL}/api/admin/events`, JSON.stringify(body), { headers: JSON_HEADERS });
  if (res.status !== 201) {
    throw new Error(`공연 등록 실패: ${res.status} ${res.body}`);
  }
  const event = res.json();
  return { eventId: event.id, gradeId: event.grades[0].id, quantity };
}

/** 응답을 결과 코드 하나로 줄인다: CREATED, REPLAYED, 에러 코드, 또는 HTTP_<status> */
export function resultOf(res) {
  if (res.status === 201) return 'CREATED';
  if (res.status === 200) return 'REPLAYED';
  try {
    const code = res.json('code');
    if (code) return code;
  } catch (e) {
    // 본문이 JSON이 아니면(연결 실패 등) 아래로
  }
  return `HTTP_${res.status}`;
}

// k6 요약(handleSummary)에는 태그별 하위 지표가 임계값으로 선언된 것만 나온다.
// 그래서 결과 코드마다 카운터를 따로 둔다. 카운터는 init 단계(스크립트 최상위)에서 만들어야 한다.
export const RESULT_CODES = [
  'CREATED', 'REPLAYED', 'SOLD_OUT', 'ALREADY_RESERVED', 'REQUEST_IN_PROGRESS',
  'STOCK_BUSY', 'STOCK_UNAVAILABLE', 'OTHER',
];

export function resultCounters(prefix) {
  const counters = {};
  for (const code of RESULT_CODES) counters[code] = new Counter(`${prefix}_${code.toLowerCase()}`);
  return counters;
}

/** 결과 하나를 센다. 목록에 없는 코드(타임아웃 HTTP_0 등)는 OTHER로, 원래 값은 태그로 남긴다. */
export function countResult(counters, result, tags = {}) {
  const known = RESULT_CODES.includes(result) ? result : 'OTHER';
  counters[known].add(1, { ...tags, detail: result });
  return known;
}

/** handleSummary용: prefix_* 카운터를 { 코드: 건수 }로 모은다. 0건은 뺀다. */
export function collectCounts(metrics, prefix) {
  const counts = {};
  for (const code of RESULT_CODES) {
    const metric = metrics[`${prefix}_${code.toLowerCase()}`];
    if (metric && metric.values.count > 0) counts[code] = metric.values.count;
  }
  return counts;
}
