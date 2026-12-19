package io.github.yho7177.ticketrush.settlement.reconcile;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.settlement.PgTxType;
import org.springframework.batch.infrastructure.item.file.transform.FieldSet;

/**
 * PG 거래 파일 한 줄 (docs/pg-file-format.md 2절).
 *
 * @param cancelTxId 취소 줄의 취소 번호. 승인 줄은 null
 */
public record PgFileLine(String pgTxId, PgTxType txType, String cancelTxId, long orderId, long amount, long pgFee,
                         LocalDateTime txAt) {

    public static final String HEADER = "pg_tx_id,tx_type,cancel_tx_id,order_id,amount,pg_fee,tx_at";
    static final String[] COLUMNS = HEADER.split(",");

    static PgFileLine of(FieldSet f) {
        String cancelTxId = f.readString("cancel_tx_id");
        return new PgFileLine(
                f.readString("pg_tx_id"),
                PgTxType.valueOf(f.readString("tx_type")),
                cancelTxId.isEmpty() ? null : cancelTxId,
                f.readLong("order_id"),
                f.readLong("amount"),
                f.readLong("pg_fee"),
                LocalDateTime.parse(f.readString("tx_at")));
    }
}
