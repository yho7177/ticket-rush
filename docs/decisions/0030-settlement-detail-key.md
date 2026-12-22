# 0030. settlement_detail의 PK는 (pg_tx_id, line_type)

- **결정:** V7에서 AUTO_INCREMENT `id`와 `UNIQUE(payment_id, line_type)`을 없애고, `pg_tx_id` 열을 더해 `(pg_tx_id, line_type)`을 PK로 둔다. 정산 Step은 거래 번호 순으로 읽고 쓴다.
- **이유:** 6단계 `reconciliation_result`에서 데드락을 낸 구조가 그대로 있었다. 파티션 8개가 1,000행씩 160청크를 동시에 upsert하게 해 확인했다.

| 키 | 첫 실행 데드락 | 재실행 데드락 |
|---|---:|---:|
| `id` PK + `UNIQUE(payment_id, line_type)` (V2) | 0 | **133 / 160청크** |
| `(settle_date, pg_tx_id, line_type)` PK + `UNIQUE(payment_id, line_type)` | 0 | 0 |
| **`(pg_tx_id, line_type)` PK** | 0 | 0 |

- **날짜를 PK에 넣지 않은 이유:** 거래 하나의 SALE 줄은 날짜와 상관없이 하나여야 한다. PK에 날짜가 있으면 이를 막을 UNIQUE가 하나 더 필요하다. `payment.pg_tx_id`가 UNIQUE라 `(pg_tx_id, line_type)`은 기존 `(payment_id, line_type)`과 같은 것을 보장한다.
- **지난 정산 보호:** 같은 거래의 줄이 다른 날짜에 이미 있으면 upsert가 그 줄을 덮어쓸 수 있다. `settle_date`가 같을 때만 값을 바꾸게 해 막는다.
- **대가:** 결제와 무관한 `ADJUSTMENT` 줄을 넣게 되면 거래 번호 대신 쓸 자체 번호를 정해야 한다.
