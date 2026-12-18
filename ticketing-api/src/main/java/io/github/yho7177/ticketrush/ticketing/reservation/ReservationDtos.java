package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import jakarta.validation.constraints.NotNull;

public final class ReservationDtos {

    private ReservationDtos() {
    }

    public record ReserveRequest(@NotNull Long ticketGradeId, @NotNull Integer quantity) {
    }

    public record ReservationResponse(Long reservationId, Long eventId, Long ticketGradeId, int quantity,
                                      ReservationStatus status, LocalDateTime expiresAt, String idempotencyKey) {

        static ReservationResponse from(Reservation r) {
            return new ReservationResponse(r.getId(), r.getEventId(), r.getTicketGradeId(), r.getQuantity(),
                    r.getStatus(), r.getExpiresAt(), r.getIdempotencyKey());
        }
    }

    /** replayed가 true면 같은 Idempotency-Key의 처음 결과를 다시 돌려준 것이다. */
    public record ReservationResult(ReservationResponse reservation, boolean replayed) {
    }
}
