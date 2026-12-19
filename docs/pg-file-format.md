# PG 거래 파일과 정답지 형식

5단계에서 만드는 파일 세 종류와 각 열의 뜻이다. 6단계 대사 배치는 PG 거래 파일을 읽고, 정답지로 결과를 검증한다.
모든 파일은 UTF-8, 쉼표 구분, 첫 줄은 헤더, 줄 끝은 `\n`이다. 시각은 서울 기준 `LocalDateTime` ISO 형식(`2026-11-30T10:00:05.123`, 0인 소수 자리는 생략된다).

```
settlement-batch dataGenerationJob ──▶ data/exports/approved-payments-D.csv ──▶ mock-pg POST /admin/pg-files
                                                                                  ├─▶ data/pg-files/pg-transactions-D.csv (+ D+1~D+3)
                                                                                  └─▶ data/pg-files/answer-key/pg-answer-key-D.csv, .summary.json
```

## 1. 승인 결제 파일 `data/exports/approved-payments-D.csv`

`exportApprovedPaymentsStep`이 남긴다. D일에 승인된 결제 전부(뒤에 환불된 것 포함), 승인 시각 순.

| 열 | 뜻 |
|---|---|
| `payment_id` | 결제 id |
| `order_id` | PG 주문 번호 = 예매 id |
| `pg_tx_id` | PG 승인 거래 번호 (`pg_yyyyMMdd_결제id`) |
| `amount` | 결제 금액(원) |
| `status` | 지금 결제 상태 `APPROVED` / `CANCELLED` |
| `approved_at` | 승인 시각 (D일 안) |
| `refund_tx_id`, `refunded_at` | 환불이 있으면 PG 취소 번호와 시각. D일 뒤일 수 있다(환불의 20%가 1~3일 뒤) |

## 2. PG 거래 파일 `data/pg-files/pg-transactions-D.csv`

4단계 mock-pg가 실시간으로 남기는 파일과 같은 형식이다([ADR 0019](decisions/0019-pg-transaction-file.md)). 생성기는 우리 승인 결제를 옮겨 적되, 정해진 비율만큼 일부러 틀리게 적는다.

| 열 | 뜻 |
|---|---|
| `pg_tx_id` | 승인 거래 번호. 취소 줄도 원래 승인의 번호를 쓴다(우리 `payment.pg_tx_id`와 맞추는 키) |
| `tx_type` | `APPROVE` / `CANCEL` |
| `cancel_tx_id` | 취소 줄의 취소 번호. 승인 줄은 비어 있다 |
| `order_id` | 주문 번호 = 예매 id |
| `amount` | PG가 기록한 금액. `AMOUNT_MISMATCH`면 우리 금액과 다르다 |
| `pg_fee` | PG 수수료(원). 승인은 `⌊PG 금액 × 2.5%⌋`, 취소는 0. **정산은 이 값을 다시 계산하지 않고 그대로 쓴다** |
| `tx_at` | 거래 시각. 이 날짜가 파일 날짜다 |

D일 뒤의 환불 취소 줄은 그 날짜의 파일(`pg-transactions-D+1.csv` 등)로 간다. 그래서 D일 파일만 보면 그 결제는 "승인"이고, 다음 날 파일에서 취소가 나온다.

## 3. 정답지 `data/pg-files/answer-key/pg-answer-key-D.csv`

일부러 넣은 불일치를 한 줄에 하나씩 적는다. 여기에 없는 우리 승인 결제는 모두 `MATCHED`다. D일 파일 하나만으로 판정할 수 있는 것만 넣었다.

| 열 | 뜻 |
|---|---|
| `result_type` | `reconciliation_result.result_type` 값과 같다 |
| `pg_tx_id`, `order_id` | 대상 거래. `MISSING_IN_OURS`는 우리 쪽에 없는 번호(`pg_yyyyMMdd_x순번`, 주문 번호 900,000,000,001부터) |
| `our_amount`, `pg_amount` | 양쪽 금액. 없는 쪽은 비어 있다 |
| `our_status`, `pg_status` | D일 끝 기준 상태. `APPROVED` / `CANCELLED` / `ABSENT`(그쪽에 거래가 없음) |

| 유형 | 기본 비율 | 만드는 방법 |
|---|---|---|
| `AMOUNT_MISMATCH` | 0.05% | PG 금액 = 우리 금액 ± 100~5,000원. 수수료도 PG 금액으로 계산 |
| `MISSING_IN_PG` | 0.03% | 승인 줄을 빼고, 뒤의 취소 줄도 뺀다 |
| `MISSING_IN_OURS` | 0.02% | 우리에게 없는 주문 번호로 승인 줄을 끼워 넣는다 |
| `STATUS_MISMATCH` | 0.01% | 우리 승인인데 PG는 같은 날 취소, 또는 우리는 같은 날 환불했는데 PG에는 취소 줄이 없음 |

- 비율은 그날 우리 승인 결제 건수 대비이며 `mockpg.generator.*`로 바꾼다. 한 결제에는 앞의 세 유형 중 많아야 하나만 걸린다. `MISSING_IN_OURS`는 따로 뽑는다.
- 각 결제의 운명은 `new Random(mix(seed, order_id))`로 정해 같은 입력·같은 시드면 파일이 바이트까지 같다. 건수는 비율에 가깝지만 정확히 같지는 않다(정확한 값은 요약 파일).
- D일 뒤 환불로 뽑힌 `STATUS_MISMATCH`는 정상으로 둔다. D일 파일로는 알 수 없는 불일치라서다.

## 4. 요약 `pg-answer-key-D.summary.json`

```json
{
  "date": "2026-11-30", "seed": 42,
  "ourApproved": 3000000, "ourApprovedAmount": ...,      // 입력(우리 승인 결제) 건수·금액
  "pgApproveLines": ..., "pgCancelLinesSameDay": ...,    // D일 PG 파일의 승인·취소 줄 수
  "pgApproveAmount": ..., "pgFeeSum": ...,               // D일 PG 승인 금액·수수료 합계
  "counts": {"MATCHED": ..., "MISSING_IN_PG": ..., ...}, // 유형별 기대 건수
  "pgFileLines": {"2026-11-30": ..., "2026-12-01": ...}  // 날짜별 파일 줄 수(헤더 제외)
}
```

6단계 대사 결과(`reconciliation_result`)의 유형별 건수가 `counts`와 같고, 불일치 행이 정답지와 한 줄씩 같으면 대사가 맞다.
