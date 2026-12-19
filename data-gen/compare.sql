-- 같은 시드로 두 번 만든 결과 비교(5단계 재현성 검사). ticket_gen(1회차)과 ticket_gen_b(2회차)를 나란히 놓는다.
-- 열 의미는 fingerprint.sql과 같다. result가 모두 SAME이면 두 번의 생성 결과가 행 단위로 같다.
-- 실행: Get-Content data-gen/compare.sql | docker compose exec -T mysql mysql -uroot -p<비밀번호> --table
SELECT 'organizer' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(platform_fee_rate * 10000) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, name, platform_fee_rate, created_at))) AS checksum FROM ticket_gen.organizer) a,
       (SELECT COUNT(*) AS row_count, SUM(platform_fee_rate * 10000) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, name, platform_fee_rate, created_at))) AS checksum FROM ticket_gen_b.organizer) b
UNION ALL
SELECT 'event' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(organizer_id) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status))) AS checksum FROM ticket_gen.event) a,
       (SELECT COUNT(*) AS row_count, SUM(organizer_id) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status))) AS checksum FROM ticket_gen_b.event) b
UNION ALL
SELECT 'ticket_grade' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(price) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, name, price, total_quantity, remaining_quantity, version))) AS checksum FROM ticket_gen.ticket_grade) a,
       (SELECT COUNT(*) AS row_count, SUM(price) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, name, price, total_quantity, remaining_quantity, version))) AS checksum FROM ticket_gen_b.ticket_grade) b
UNION ALL
SELECT 'member' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, NULL AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, email, name, created_at))) AS checksum FROM ticket_gen.member) a,
       (SELECT COUNT(*) AS row_count, NULL AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, email, name, created_at))) AS checksum FROM ticket_gen_b.member) b
UNION ALL
SELECT 'reservation' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(quantity) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, ticket_grade_id, member_id, quantity, status, expires_at, idempotency_key, created_at))) AS checksum FROM ticket_gen.reservation) a,
       (SELECT COUNT(*) AS row_count, SUM(quantity) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, ticket_grade_id, member_id, quantity, status, expires_at, idempotency_key, created_at))) AS checksum FROM ticket_gen_b.reservation) b
UNION ALL
SELECT 'payment' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, reservation_id, pg_tx_id, amount, status, approved_at, IFNULL(cancelled_at, '-'), created_at))) AS checksum FROM ticket_gen.payment) a,
       (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, reservation_id, pg_tx_id, amount, status, approved_at, IFNULL(cancelled_at, '-'), created_at))) AS checksum FROM ticket_gen_b.payment) b
UNION ALL
SELECT 'payment_approved' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, NULL AS checksum FROM ticket_gen.payment WHERE status = 'APPROVED') a,
       (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, NULL AS checksum FROM ticket_gen_b.payment WHERE status = 'APPROVED') b
UNION ALL
SELECT 'refund' AS table_name,
       a.row_count AS a_rows, b.row_count AS b_rows, a.amount_sum AS a_sum, b.amount_sum AS b_sum,
       a.checksum AS a_checksum, b.checksum AS b_checksum,
       IF(a.row_count = b.row_count AND a.amount_sum <=> b.amount_sum AND a.checksum <=> b.checksum, 'SAME', 'DIFF') AS result
  FROM (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, payment_id, amount, pg_refund_tx_id, reason, refunded_at))) AS checksum FROM ticket_gen.refund) a,
       (SELECT COUNT(*) AS row_count, SUM(amount) AS amount_sum, BIT_XOR(CRC32(CONCAT_WS('|', id, payment_id, amount, pg_refund_tx_id, reason, refunded_at))) AS checksum FROM ticket_gen_b.refund) b
;
