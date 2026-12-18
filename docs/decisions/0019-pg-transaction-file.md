# 0019. mock-pg: 메모리 원장 + 날짜별 거래 CSV

- **결정:** mock-pg는 거래 원장을 메모리(`ConcurrentHashMap`, 주문 번호 = reservationId)에 두고, 승인·취소를 `/data/pg-files/pg-transactions-yyyy-MM-dd.csv`(서울 날짜)에 한 줄씩 덧붙인다. compose에서 `./data/pg-files`를 mock-pg는 읽기·쓰기, settlement-batch는 읽기 전용으로 마운트한다.
- **CSV 열:** `pg_tx_id,tx_type,cancel_tx_id,order_id,amount,pg_fee,tx_at`. 취소 줄은 원래 승인의 `pg_tx_id`와 취소 번호 `cancel_tx_id`를 함께 쓰고, PG 수수료는 0(전액 취소는 수수료를 돌려준다고 가정)이다. 승인 수수료는 `⌊금액 × 2.5%⌋`.
- **실패 주입(설정값):** 지연 범위, 거절률, 타임아웃률(승인은 하고 응답만 늦게), 웹훅 중복률. compose 기본값은 지연 50~500ms, 거절 5%, 타임아웃 3%, 중복 웹훅 10%.
- **같은 주문 번호는 중복 승인 거절(409):** 처리 중이거나 승인된 주문이면 거절, 거절됐던 주문은 다시 받는다. 취소는 멱등(같은 취소 번호, CSV는 한 번만).
- **제약:** 재시작하면 원장이 비어 이전 거래를 조회할 수 없다. DB를 비우고 예매 id가 1부터 다시 시작하면 mock-pg도 재시작해야 한다(부하 테스트 스크립트가 한다). CSV는 남는다.
