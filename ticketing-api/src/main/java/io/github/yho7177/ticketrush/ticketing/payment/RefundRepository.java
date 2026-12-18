package io.github.yho7177.ticketrush.ticketing.payment;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface RefundRepository extends JpaRepository<Refund, Long> {

    Optional<Refund> findFirstByPaymentId(Long paymentId);
}
