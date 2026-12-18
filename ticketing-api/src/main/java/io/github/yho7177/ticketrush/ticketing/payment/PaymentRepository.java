package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 상태 변경은 "WHERE status = 이전 상태" 조건부 UPDATE다. 바뀐 행 수(0 또는 1)로 누가 이겼는지 안다.
 * 응답과 웹훅이 둘 다 와도, 동시에 와도, 먼저 바꾼 쪽만 1행을 얻는다.
 */
public interface PaymentRepository extends JpaRepository<Payment, Long> {

    Optional<Payment> findByReservationId(Long reservationId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Payment p set p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.APPROVED, "
            + "p.pgTxId = :pgTxId, p.approvedAt = :approvedAt "
            + "where p.id = :id and p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.READY")
    int approveIfReady(@Param("id") long id, @Param("pgTxId") String pgTxId, @Param("approvedAt") LocalDateTime approvedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Payment p set p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.FAILED "
            + "where p.id = :id and p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.READY")
    int failIfReady(@Param("id") long id);

    /** 거절된 결제를 다시 시도한다(예매 1건당 결제 행은 하나라 행을 재사용). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Payment p set p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.READY, "
            + "p.amount = :amount, p.createdAt = :now "
            + "where p.id = :id and p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.FAILED")
    int retryIfFailed(@Param("id") long id, @Param("amount") long amount, @Param("now") LocalDateTime now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Payment p set p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.CANCELLED, "
            + "p.cancelledAt = :cancelledAt "
            + "where p.id = :id and p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.APPROVED")
    int cancelIfApproved(@Param("id") long id, @Param("cancelledAt") LocalDateTime cancelledAt);

    List<Payment> findByStatusAndCreatedAtBeforeOrderByCreatedAtAsc(PaymentStatus status, LocalDateTime before, Limit limit);

    /** 승인됐는데 예매가 만료·취소된 결제(자동 취소 대상). 자동 취소가 PG 오류로 실패했을 때 다시 잡는다. */
    @Query("select p from Payment p, io.github.yho7177.ticketrush.ticketing.reservation.Reservation r "
            + "where r.id = p.reservationId "
            + "and p.status = io.github.yho7177.ticketrush.domain.payment.PaymentStatus.APPROVED "
            + "and r.status in (io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.EXPIRED, "
            + "io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.CANCELLED) "
            + "order by p.id")
    List<Payment> findApprovedWithDeadReservation(Limit limit);
}
