-- 한 공연의 판매 결과 검증. @event_id를 앞에 붙여 실행한다:
--   SET @event_id = 3;  (이어서 이 파일)
-- 판매 중인 예매 = 결제 대기(PENDING_PAYMENT) + 확정(CONFIRMED). 만료·취소된 예매는 재고를 돌려놨으므로 뺀다.
-- 실패 조건: oversold > 0, duplicate_members > 0 (판매 중인 예매가 회원당 2건 이상), sold_minus_reserved ≠ 0 (DB 재고와 예매가 어긋남)
-- 만료·취소 뒤 다시 예매할 수 있으므로(V5) 회원 중복은 판매 중인 예매(active_member_id)로만 센다.
-- Redis 재고는 따로 본다(DB 남은 수량과 같아야 한다):
--   docker compose exec redis redis-cli -n 1 GET stock:<grade_id>
-- 앞 10열의 순서는 run-strategies.ps1이 위치로 읽으므로 바꾸지 않는다. 열은 뒤에만 붙인다.
SELECT g.id                                                                AS grade_id,
       g.total_quantity                                                    AS total,
       g.remaining_quantity                                                AS db_remaining,
       g.total_quantity - g.remaining_quantity                             AS sold,
       COUNT(CASE WHEN r.status IN ('PENDING_PAYMENT', 'CONFIRMED') THEN 1 END) AS reservations,
       COALESCE(SUM(CASE WHEN r.status IN ('PENDING_PAYMENT', 'CONFIRMED') THEN r.quantity END), 0) AS reserved_quantity,
       COUNT(DISTINCT r.member_id)                                         AS members,
       GREATEST(COALESCE(SUM(CASE WHEN r.status IN ('PENDING_PAYMENT', 'CONFIRMED') THEN r.quantity END), 0)
                - g.total_quantity, 0)                                     AS oversold,
       COUNT(r.active_member_id) - COUNT(DISTINCT r.active_member_id)      AS duplicate_members,
       (g.total_quantity - g.remaining_quantity)
           - COALESCE(SUM(CASE WHEN r.status IN ('PENDING_PAYMENT', 'CONFIRMED') THEN r.quantity END), 0) AS sold_minus_reserved,
       COUNT(CASE WHEN r.status = 'PENDING_PAYMENT' THEN 1 END)            AS pending,
       COUNT(CASE WHEN r.status = 'CONFIRMED' THEN 1 END)                  AS confirmed,
       COUNT(CASE WHEN r.status = 'EXPIRED' THEN 1 END)                    AS expired,
       COUNT(CASE WHEN r.status = 'CANCELLED' THEN 1 END)                  AS cancelled
FROM ticket_grade g
LEFT JOIN reservation r ON r.ticket_grade_id = g.id
WHERE g.event_id = @event_id
GROUP BY g.id, g.total_quantity, g.remaining_quantity;
