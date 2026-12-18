package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "reservation")
public class Reservation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long eventId;

    private Long ticketGradeId;

    private Long memberId;

    private int quantity;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private ReservationStatus status;

    private LocalDateTime expiresAt;

    private String idempotencyKey;

    private LocalDateTime createdAt;

    protected Reservation() {
    }

    static Reservation pending(ReservationDraft d) {
        Reservation r = new Reservation();
        r.eventId = d.eventId();
        r.ticketGradeId = d.ticketGradeId();
        r.memberId = d.memberId();
        r.quantity = d.quantity();
        r.status = ReservationStatus.PENDING_PAYMENT;
        r.expiresAt = d.expiresAt();
        r.idempotencyKey = d.idempotencyKey();
        r.createdAt = d.createdAt();
        return r;
    }

    public Long getId() { return id; }
    public Long getEventId() { return eventId; }
    public Long getTicketGradeId() { return ticketGradeId; }
    public Long getMemberId() { return memberId; }
    public int getQuantity() { return quantity; }
    public ReservationStatus getStatus() { return status; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public String getIdempotencyKey() { return idempotencyKey; }
}
