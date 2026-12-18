-- 결제·환불 정합성 (4단계). verify.sql과 같이 @event_id를 앞에 붙인다.
-- 만료·복구 작업이 다 돈 뒤(결제 기한 + 만료 주기 + 결제 복구 주기)에 0이어야 하는 열:
--   payments_ready              PG 결과를 아직 모르는 결제
--   confirmed_without_approved  확정 예매인데 승인 결제가 없다
--   approved_on_dead            승인 결제인데 예매가 만료·취소됐다(자동 취소가 안 됨 = 돈만 받음)
--   cancelled_on_confirmed      결제는 취소됐는데 예매는 확정(좌석만 가짐)
--   refund_on_live              환불했는데 예매가 살아 있다
--   refund_amount_mismatch      환불 금액 ≠ 결제 금액(전액 환불만 한다)
--   duplicate_refunds           한 결제에 환불 2건 이상
-- 나머지는 건수(정보). pg_approve_expected/pg_cancel_expected는 mock-pg CSV의 APPROVE/CANCEL 줄 수와 같아야 한다.
SELECT COUNT(CASE WHEN p.status = 'READY' THEN 1 END)                                       AS payments_ready,
       (SELECT COUNT(*) FROM reservation r2
         WHERE r2.event_id = @event_id AND r2.status = 'CONFIRMED'
           AND NOT EXISTS (SELECT 1 FROM payment p2 WHERE p2.reservation_id = r2.id AND p2.status = 'APPROVED'))
                                                                                            AS confirmed_without_approved,
       COUNT(CASE WHEN p.status = 'APPROVED' AND r.status <> 'CONFIRMED' THEN 1 END)        AS approved_on_dead,
       COUNT(CASE WHEN p.status = 'CANCELLED' AND r.status = 'CONFIRMED' THEN 1 END)        AS cancelled_on_confirmed,
       COUNT(CASE WHEN f.id IS NOT NULL AND r.status <> 'CANCELLED' THEN 1 END)             AS refund_on_live,
       COUNT(CASE WHEN f.id IS NOT NULL AND f.amount <> p.amount THEN 1 END)                AS refund_amount_mismatch,
       (SELECT COUNT(*) FROM (SELECT f3.payment_id FROM refund f3 JOIN payment p3 ON p3.id = f3.payment_id
                                JOIN reservation r3 ON r3.id = p3.reservation_id
                               WHERE r3.event_id = @event_id GROUP BY f3.payment_id HAVING COUNT(*) > 1) d)
                                                                                            AS duplicate_refunds,
       COUNT(CASE WHEN p.status = 'APPROVED' THEN 1 END)                                    AS approved,
       COUNT(CASE WHEN p.status = 'FAILED' THEN 1 END)                                      AS failed,
       COUNT(CASE WHEN p.status = 'CANCELLED' AND f.id IS NOT NULL THEN 1 END)              AS refunded,
       COUNT(CASE WHEN p.status = 'CANCELLED' AND f.id IS NULL THEN 1 END)                  AS auto_cancelled,
       COUNT(p.pg_tx_id)                                                                    AS pg_approve_expected,
       COUNT(CASE WHEN p.status = 'CANCELLED' THEN 1 END)                                   AS pg_cancel_expected,
       COALESCE(SUM(CASE WHEN p.status = 'APPROVED' THEN p.amount END), 0)                  AS net_amount
FROM payment p
JOIN reservation r ON r.id = p.reservation_id
LEFT JOIN refund f ON f.payment_id = p.id
WHERE r.event_id = @event_id;
