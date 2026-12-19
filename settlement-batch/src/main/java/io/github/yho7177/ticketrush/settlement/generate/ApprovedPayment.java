package io.github.yho7177.ticketrush.settlement.generate;

import java.time.LocalDateTime;

/**
 * exportApprovedPaymentsStep이 남기는 CSV 한 줄. 그날 승인된 결제와 (있다면) 그 환불.
 * mock-pg의 PG 파일 생성기가 이 파일을 읽는다. 형식: docs/pg-file-format.md
 */
public record ApprovedPayment(long paymentId, long orderId, String pgTxId, long amount, String status,
                              LocalDateTime approvedAt, String refundTxId, LocalDateTime refundedAt) {

    public static final String HEADER = "payment_id,order_id,pg_tx_id,amount,status,approved_at,refund_tx_id,refunded_at";

    public String toCsv() {
        return paymentId + "," + orderId + "," + pgTxId + "," + amount + "," + status + "," + approvedAt + ","
                + (refundTxId == null ? "" : refundTxId) + "," + (refundedAt == null ? "" : refundedAt.toString());
    }
}
