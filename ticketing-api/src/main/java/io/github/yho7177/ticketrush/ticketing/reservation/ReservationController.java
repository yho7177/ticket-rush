package io.github.yho7177.ticketrush.ticketing.reservation;

import java.net.URI;

import io.github.yho7177.ticketrush.ticketing.member.CurrentMemberId;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResponse;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResult;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReserveRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReservationController {

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final ReservationService reservationService;
    private final ReservationCancelService cancelService;

    public ReservationController(ReservationService reservationService, ReservationCancelService cancelService) {
        this.reservationService = reservationService;
        this.cancelService = cancelService;
    }

    /** 새로 만들면 201, 같은 Idempotency-Key의 처음 결과를 돌려주면 200. */
    @PostMapping("/api/events/{eventId}/reservations")
    public ResponseEntity<ReservationResponse> reserve(@PathVariable long eventId,
                                                       @CurrentMemberId long memberId,
                                                       @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
                                                       @Valid @RequestBody ReserveRequest request) {
        ReservationResult result = reservationService.reserve(eventId, memberId, request, idempotencyKey);
        if (result.replayed()) {
            return ResponseEntity.ok(result.reservation());
        }
        return ResponseEntity.created(URI.create("/api/reservations/" + result.reservation().reservationId()))
                .body(result.reservation());
    }

    /** 결제 전 취소. 재고를 돌려놓는다. 이미 취소됐으면 같은 결과(200). Idempotency-Key를 받는다. */
    @DeleteMapping("/api/reservations/{reservationId}")
    public ReservationResponse cancel(@PathVariable long reservationId, @CurrentMemberId long memberId) {
        return cancelService.cancel(reservationId, memberId);
    }
}
