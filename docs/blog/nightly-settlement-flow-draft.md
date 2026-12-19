# 야간 정산 Job 흐름 (초안)

블로그·README에 넣을 그림 초안. GitHub에서 Mermaid로 그려진다. 6단계는 판정까지, 정산 계산은 7단계.

```mermaid
flowchart TD
    file[/"PG 거래 파일<br/>pg-transactions-D.csv"/] --> load
    subgraph job["nightlySettlementJob (targetDate=D, 같은 날짜 = 같은 JobInstance)"]
        load["① pgFileLoadStep<br/>FlatFileItemReader → pg_transaction<br/>INSERT … ON DUPLICATE KEY UPDATE, 청크 5,000"]
        pgside["② pgSideReconcileStep (파티션 4개, 거래 번호 구간)<br/>PG 승인 줄 LEFT JOIN 같은 날 취소 줄 · 우리 결제<br/>MATCHED · MISSING_IN_OURS · AMOUNT_MISMATCH · STATUS_MISMATCH"]
        ourside["③ ourSideReconcileStep<br/>D일 승인 결제 중 PG 승인 줄 없음 (반조인)<br/>MISSING_IN_PG"]
        decide{"④ 판정 Decider<br/>불일치 / 전체 > 1% ?"}
        settle["⑤ settlementStep<br/>MATCHED만 정산 (7단계)"]
        halt["Job FAILED<br/>ERROR 로그 · halted 지표 · Prometheus 경보"]
        load --> pgside --> ourside --> decide
        decide -- "CONTINUE (≤ 1%)" --> settle
        decide -- "HALT (> 1%)" --> halt
    end
    pgside & ourside -.->|"upsert, PK (settle_date, pg_tx_id)<br/>거래당 결과 1행"| result[("reconciliation_result")]
    result --> api["GET /api/admin/reconciliations?date=<br/>유형별 건수 · 불일치 목록"]
    halt -. "PG 파일을 다시 받아 같은 날짜로 재시작<br/>①~④를 처음부터 (덮어쓰기라 건수 그대로)" .-> load
```

## 그림에 붙일 설명 (짧게)

- **양방향 대사:** PG 파일 기준으로 한 번(PG에만 있거나 금액·상태가 다름), 우리 결제 기준으로 한 번(우리에게만 있음). 한쪽만 보면 반대쪽에만 있는 거래를 놓친다.
- **정산 전에 멈춘다:** 불일치가 1%를 넘으면 파일 자체가 잘못됐을 가능성이 커서 정산하지 않는다. 운영자가 고친 파일로 재시작하면 처음부터 다시 하고, 결과는 덮어쓰기라 건수가 늘지 않는다.
- **300만 건:** 일부러 섞은 불일치 3,235건을 정답지와 한 건도 다르지 않게 찾았다. Step별 시간은 [측정](../measurements/reconciliation.md).
