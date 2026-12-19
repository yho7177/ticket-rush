-- 생성 결과 지문(5단계 재현성 검사). 테이블마다 건수, 금액 합계, 행 전체 내용의 체크섬을 낸다.
-- 같은 시드로 두 번 만든 DB에서 이 결과가 같으면 건수·합계뿐 아니라 모든 행의 모든 열이 같다.
-- checksum = BIT_XOR(CRC32(열을 | 로 이은 문자열)). 행 순서와 무관하다.
-- 실행: docker compose exec -T mysql mysql -uroot -p<비밀번호> <DB> < data-gen/fingerprint.sql
SELECT 'organizer' AS table_name, COUNT(*) AS row_count, SUM(platform_fee_rate * 10000) AS amount_sum,
       BIT_XOR(CRC32(CONCAT_WS('|', id, name, platform_fee_rate, created_at))) AS checksum
  FROM organizer
UNION ALL
SELECT 'event', COUNT(*), SUM(organizer_id),
       BIT_XOR(CRC32(CONCAT_WS('|', id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status)))
  FROM event
UNION ALL
SELECT 'ticket_grade', COUNT(*), SUM(price),
       BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, name, price, total_quantity, remaining_quantity, version)))
  FROM ticket_grade
UNION ALL
SELECT 'member', COUNT(*), NULL,
       BIT_XOR(CRC32(CONCAT_WS('|', id, email, name, created_at)))
  FROM member
UNION ALL
SELECT 'reservation', COUNT(*), SUM(quantity),
       BIT_XOR(CRC32(CONCAT_WS('|', id, event_id, ticket_grade_id, member_id, quantity, status, expires_at,
                               idempotency_key, created_at)))
  FROM reservation
UNION ALL
SELECT 'payment', COUNT(*), SUM(amount),
       BIT_XOR(CRC32(CONCAT_WS('|', id, reservation_id, pg_tx_id, amount, status, approved_at, IFNULL(cancelled_at, '-'), created_at)))
  FROM payment
UNION ALL
SELECT 'payment_approved', COUNT(*), SUM(amount), NULL
  FROM payment WHERE status = 'APPROVED'
UNION ALL
SELECT 'refund', COUNT(*), SUM(amount),
       BIT_XOR(CRC32(CONCAT_WS('|', id, payment_id, amount, pg_refund_tx_id, reason, refunded_at)))
  FROM refund;
