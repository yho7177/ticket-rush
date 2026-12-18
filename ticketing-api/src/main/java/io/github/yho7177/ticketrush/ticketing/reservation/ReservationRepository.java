package io.github.yho7177.ticketrush.ticketing.reservation;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {

    Optional<Reservation> findByIdempotencyKey(String idempotencyKey);

    boolean existsByEventIdAndMemberId(Long eventId, Long memberId);
}
