package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 예매 1건의 결제(1:1). 상태 변경은 전부 PaymentRepository의 조건부 UPDATE로 한다. */
@Entity
@Table(name = "payment")
public class Payment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long reservationId;

    private String pgTxId;

    private long amount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private PaymentStatus status;

    private LocalDateTime approvedAt;

    private LocalDateTime cancelledAt;

    private LocalDateTime createdAt;

    protected Payment() {
    }

    static Payment ready(long reservationId, long amount, LocalDateTime now) {
        Payment p = new Payment();
        p.reservationId = reservationId;
        p.amount = amount;
        p.status = PaymentStatus.READY;
        p.createdAt = now;
        return p;
    }

    public Long getId() { return id; }
    public Long getReservationId() { return reservationId; }
    public String getPgTxId() { return pgTxId; }
    public long getAmount() { return amount; }
    public PaymentStatus getStatus() { return status; }
    public LocalDateTime getApprovedAt() { return approvedAt; }
    public LocalDateTime getCancelledAt() { return cancelledAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
