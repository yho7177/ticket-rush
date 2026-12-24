-- 이월 검산(8단계, ADR 0033): 확정된 정산에서 음수가 사라지거나 두 번 빠지지 않았는지 모든 날짜를 한 번에 본다.
-- 모든 줄이 SAME이면 통과다. payout_amount 자체가 맞는지는 settlement-check.sql이 날짜별로 확인한다.
-- 이월은 정산 날짜가 아니라 확정한 순서로 이어진다. 늦게 돈 날짜는 나중에 확정되기 때문이다.

WITH
confirmed AS (
    SELECT organizer_id, status, payout_amount, carry_in, final_payout, carry_out, paid_at,
           LAG(carry_out, 1, 0) OVER (PARTITION BY organizer_id ORDER BY confirmed_at, id) AS previous_carry_out,
           ROW_NUMBER() OVER (PARTITION BY organizer_id ORDER BY confirmed_at DESC, id DESC) AS from_last
      FROM settlement
     WHERE status <> 'CALCULATED'
),
by_organizer AS (
    SELECT organizer_id, SUM(payout_amount) AS payout, SUM(final_payout) AS final_payout,
           SUM(IF(from_last = 1, carry_out, 0)) AS balance
      FROM confirmed GROUP BY organizer_id
)
SELECT check_item, expected, actual, IF(expected = actual, 'SAME', 'DIFF') AS result FROM (
-- 1) 행마다: 받을 음수를 먼저 빼고, 남으면 지급, 모자라면 넘긴다
SELECT 'rows with wrong amounts' AS check_item, 0 AS expected, COUNT(*) AS actual
  FROM confirmed
 WHERE NOT (carry_in <= 0
        AND final_payout <=> GREATEST(payout_amount + carry_in, 0)
        AND carry_out <=> LEAST(payout_amount + carry_in, 0)
        AND (status = 'PAID') = (paid_at IS NOT NULL))
UNION ALL
-- 2) 앞에서 넘긴 음수를 바로 다음 확정이 그대로 받았는가. 빠뜨림과 중복 차감이 여기서 드러난다
SELECT 'carry_in not equal to previous carry_out', 0, COUNT(*)
  FROM confirmed WHERE NOT (carry_in <=> previous_carry_out)
UNION ALL
-- 3) 기획사별: 지금까지의 지급액 합 = 실제 지급한 합 + 아직 남은 음수
SELECT 'organizers not balanced', 0, COUNT(*)
  FROM by_organizer WHERE NOT (payout <=> final_payout + balance)
UNION ALL
SELECT 'payout sum', (SELECT COALESCE(SUM(payout), 0) FROM by_organizer),
       (SELECT COALESCE(SUM(final_payout + balance), 0) FROM by_organizer)
) c;
