package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 전액 환불. PG 취소가 성공한 뒤에만 남긴다. */
@Entity
@Table(name = "refund")
public class Refund {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long paymentId;

    private long amount;

    private String pgRefundTxId;

    private String reason;

    private LocalDateTime refundedAt;

    protected Refund() {
    }

    static Refund of(long paymentId, long amount, String pgRefundTxId, String reason, LocalDateTime refundedAt) {
        Refund r = new Refund();
        r.paymentId = paymentId;
        r.amount = amount;
        r.pgRefundTxId = pgRefundTxId;
        r.reason = reason;
        r.refundedAt = refundedAt;
        return r;
    }

    public Long getId() { return id; }
    public Long getPaymentId() { return paymentId; }
    public long getAmount() { return amount; }
    public String getPgRefundTxId() { return pgRefundTxId; }
    public String getReason() { return reason; }
    public LocalDateTime getRefundedAt() { return refundedAt; }
}
