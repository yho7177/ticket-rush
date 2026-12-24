-- 정산 검산(7단계): 정산 결과가 원본(payment, refund, PG 파일)에서 다시 계산한 값과 1원도 다르지 않은지 본다.
-- 배치의 Java 계산도, 대사 결과(reconciliation_result)도 쓰지 않는다. 수수료는 배치와 같은 규칙(1원 미만 버림)을 SQL로 따로 적었다.
-- 미리 정할 것
--   @settle_date : 정산 날짜
-- 모든 줄이 SAME이면 통과다. 전제: 정산한 뒤 organizer.platform_fee_rate가 바뀌지 않았다.
-- 환불은 판매한 날의 SALE 줄을 뒤집은 값이어야 한다. 그 SALE 줄은 판매한 날짜로 이 검산을 돌려 확인한다.

WITH
-- 정산해야 하는 판매: 우리 결제와 PG 승인의 금액이 같고, 그날이 끝난 시점의 상태가 같은 것
sale AS (
    SELECT t.pg_tx_id, p.id AS payment_id, o.id AS organizer_id, p.amount AS gross,
           CAST(FLOOR(p.amount * o.platform_fee_rate) AS SIGNED) AS platform_fee, t.pg_fee
      FROM pg_transaction t
      LEFT JOIN pg_transaction c ON c.settle_date = t.settle_date AND c.pg_tx_id = t.pg_tx_id AND c.tx_type = 'CANCEL'
      JOIN payment p ON p.pg_tx_id = t.pg_tx_id
      JOIN reservation v ON v.id = p.reservation_id
      JOIN event e ON e.id = v.event_id
      JOIN organizer o ON o.id = e.organizer_id
     WHERE t.settle_date = @settle_date AND t.tx_type = 'APPROVE'
       AND p.amount = t.amount
       AND CASE WHEN p.cancelled_at < DATE(@settle_date) + INTERVAL 1 DAY THEN c.id IS NOT NULL
                WHEN p.status IN ('APPROVED', 'CANCELLED') THEN c.id IS NULL
                ELSE FALSE END
       -- 수수료 합이 결제금액보다 크면 데이터 오류라 건너뛴다(ADR 0031)
       AND FLOOR(p.amount * o.platform_fee_rate) + t.pg_fee <= p.amount
),
-- 차감해야 하는 환불: 그날 PG 취소 줄과 SALE 줄이 있고, 우리도 취소했고, 금액이 같은 것
-- 우리 취소 = 취소 번호가 같은 refund, 또는 refund 없이 CANCELLED인 결제(만료와 승인이 겹쳐 자동 취소)
refund_line AS (
    SELECT t.pg_tx_id, s.payment_id, s.organizer_id, s.gross_amount AS gross, s.platform_fee, s.pg_fee
      FROM pg_transaction t
      JOIN payment p ON p.pg_tx_id = t.pg_tx_id
      LEFT JOIN refund r ON r.payment_id = p.id
      JOIN settlement_detail s ON s.pg_tx_id = t.pg_tx_id AND s.line_type = 'SALE' AND s.payment_id = p.id
     WHERE t.settle_date = @settle_date AND t.tx_type = 'CANCEL'
       AND (r.pg_refund_tx_id = t.cancel_tx_id OR (r.id IS NULL AND p.status = 'CANCELLED'))
       AND COALESCE(r.amount, p.amount) = s.gross_amount AND t.amount = s.gross_amount
),
by_organizer AS (
    SELECT organizer_id, SUM(sales) AS sales, SUM(refunds) AS refunds, SUM(platform_fee) AS platform_fee, SUM(pg_fee) AS pg_fee
      FROM (SELECT organizer_id, SUM(gross) AS sales, 0 AS refunds, SUM(platform_fee) AS platform_fee, SUM(pg_fee) AS pg_fee
              FROM sale GROUP BY organizer_id
            UNION ALL
            SELECT organizer_id, 0, SUM(gross), -SUM(platform_fee), -SUM(pg_fee)
              FROM refund_line GROUP BY organizer_id) u
     GROUP BY organizer_id
)
SELECT check_item, expected, actual, IF(expected = actual, 'SAME', 'DIFF') AS result FROM (
-- 1) 줄 수. 2)와 함께 보면 남는 줄도 빠진 줄도 없다
SELECT 'SALE line count' AS check_item, (SELECT COUNT(*) FROM sale) AS expected,
       (SELECT COUNT(*) FROM settlement_detail WHERE settle_date = @settle_date AND line_type = 'SALE') AS actual
UNION ALL
SELECT 'REFUND line count', (SELECT COUNT(*) FROM refund_line),
       (SELECT COUNT(*) FROM settlement_detail WHERE settle_date = @settle_date AND line_type = 'REFUND')
UNION ALL
-- 2) 줄마다 기획사·금액·수수료·지급액이 모두 같은가
SELECT 'SALE lines not identical', 0, COUNT(*)
  FROM sale x
  LEFT JOIN settlement_detail d ON d.pg_tx_id = x.pg_tx_id AND d.line_type = 'SALE'
 WHERE NOT (d.settle_date <=> DATE(@settle_date) AND d.payment_id <=> x.payment_id AND d.organizer_id <=> x.organizer_id
        AND d.gross_amount <=> x.gross AND d.platform_fee <=> x.platform_fee AND d.pg_fee <=> x.pg_fee
        AND d.net_amount <=> x.gross - x.platform_fee - x.pg_fee)
UNION ALL
SELECT 'REFUND lines not identical', 0, COUNT(*)
  FROM refund_line x
  LEFT JOIN settlement_detail d ON d.pg_tx_id = x.pg_tx_id AND d.line_type = 'REFUND'
 WHERE NOT (d.settle_date <=> DATE(@settle_date) AND d.payment_id <=> x.payment_id AND d.organizer_id <=> x.organizer_id
        AND d.gross_amount <=> -x.gross AND d.platform_fee <=> -x.platform_fee AND d.pg_fee <=> -x.pg_fee
        AND d.net_amount <=> -(x.gross - x.platform_fee - x.pg_fee))
UNION ALL
-- 3) 기획사별 합계
SELECT 'organizer count', (SELECT COUNT(*) FROM by_organizer),
       (SELECT COUNT(*) FROM settlement WHERE settle_date = @settle_date)
UNION ALL
SELECT 'organizers not identical', 0, COUNT(*)
  FROM by_organizer x
  LEFT JOIN settlement s ON s.settle_date = @settle_date AND s.organizer_id = x.organizer_id
 WHERE NOT (s.total_sales <=> x.sales AND s.total_refunds <=> x.refunds AND s.platform_fee <=> x.platform_fee
        AND s.pg_fee <=> x.pg_fee AND s.payout_amount <=> x.sales - x.refunds - x.platform_fee - x.pg_fee)
UNION ALL
SELECT 'payout sum', (SELECT COALESCE(SUM(sales - refunds - platform_fee - pg_fee), 0) FROM by_organizer),
       (SELECT COALESCE(SUM(payout_amount), 0) FROM settlement WHERE settle_date = @settle_date)
) c;
