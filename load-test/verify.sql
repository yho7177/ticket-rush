-- 한 공연의 판매 결과 검증. @event_id를 앞에 붙여 실행한다:
--   SET @event_id = 3;  (이어서 이 파일)
-- oversold > 0 이거나 duplicate_members > 0 이면 실패다. Redis 재고는 따로 본다:
--   docker compose exec redis redis-cli -n 1 GET stock:<grade_id>
SELECT g.id                                               AS grade_id,
       g.total_quantity                                   AS total,
       g.remaining_quantity                               AS db_remaining,
       g.total_quantity - g.remaining_quantity            AS sold,
       COUNT(r.id)                                        AS reservations,
       COALESCE(SUM(r.quantity), 0)                       AS reserved_quantity,
       COUNT(DISTINCT r.member_id)                        AS members,
       GREATEST(COALESCE(SUM(r.quantity), 0) - g.total_quantity, 0) AS oversold,
       COUNT(r.id) - COUNT(DISTINCT r.member_id)          AS duplicate_members,
       (g.total_quantity - g.remaining_quantity) - COALESCE(SUM(r.quantity), 0) AS sold_minus_reserved
FROM ticket_grade g
LEFT JOIN reservation r ON r.ticket_grade_id = g.id
WHERE g.event_id = @event_id
GROUP BY g.id, g.total_quantity, g.remaining_quantity;
