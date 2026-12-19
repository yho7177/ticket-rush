-- 정답지 검산(6단계): 대사 결과(reconciliation_result)가 정답지와 한 건도 다르지 않은지 본다.
-- 미리 정할 것
--   answer_key 테이블: 정답지 CSV(pg-answer-key-D.csv)를 그대로 담는다. 빈 금액은 NULL (data-gen/run-reconciliation.ps1이 적재)
--   @settle_date      : 대사 날짜
--   @expected_matched : 요약 파일(.summary.json)의 counts.MATCHED
-- 모든 줄이 SAME이면 통과다. 유형별 건수뿐 아니라 불일치 행마다 유형·금액·양쪽 상태까지 같아야 한다.

SELECT check_item, expected, actual, IF(expected = actual, 'SAME', 'DIFF') AS result FROM (
-- 1) 정답지의 불일치마다: 같은 거래 번호의 결과가 있고, 유형·금액·상태가 모두 같은가
SELECT 'answer_key rows without identical result' AS check_item,
       0 AS expected,
       COUNT(*) AS actual
  FROM answer_key k
  LEFT JOIN reconciliation_result r
         ON r.settle_date = @settle_date AND r.pg_tx_id = k.pg_tx_id
 WHERE r.pg_tx_id IS NULL
    OR r.result_type <> k.result_type
    OR NOT (r.our_amount <=> k.our_amount)
    OR NOT (r.pg_amount <=> k.pg_amount)
    OR COALESCE(r.our_status, 'ABSENT') <> k.our_status
    OR COALESCE(r.pg_status, 'ABSENT') <> k.pg_status

UNION ALL
-- 2) 반대 방향: 정답지에 없는 불일치를 만들지 않았는가(오탐)
SELECT 'mismatch results not in answer_key', 0, COUNT(*)
  FROM reconciliation_result r
  LEFT JOIN answer_key k ON k.pg_tx_id = r.pg_tx_id
 WHERE r.settle_date = @settle_date AND r.result_type <> 'MATCHED' AND k.pg_tx_id IS NULL

UNION ALL
-- 3) 유형별 건수
SELECT CONCAT('count ', t.result_type),
       CASE WHEN t.result_type = 'MATCHED' THEN @expected_matched
            ELSE (SELECT COUNT(*) FROM answer_key k WHERE k.result_type = t.result_type) END,
       (SELECT COUNT(*) FROM reconciliation_result r WHERE r.settle_date = @settle_date AND r.result_type = t.result_type)
  FROM (SELECT 'MATCHED' AS result_type UNION ALL SELECT 'AMOUNT_MISMATCH' UNION ALL SELECT 'MISSING_IN_PG'
        UNION ALL SELECT 'MISSING_IN_OURS' UNION ALL SELECT 'STATUS_MISMATCH') t

UNION ALL
-- 4) MATCHED 행은 금액·상태가 양쪽 다 있고 같아야 한다
SELECT 'MATCHED rows with different sides', 0, COUNT(*)
  FROM reconciliation_result r
 WHERE r.settle_date = @settle_date AND r.result_type = 'MATCHED'
   AND NOT (r.our_amount <=> r.pg_amount AND r.our_status <=> r.pg_status AND r.payment_id IS NOT NULL)
) c
