package io.github.yho7177.ticketrush.ticketing.reservation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {

    Optional<Reservation> findByIdempotencyKey(String idempotencyKey);

    /** 판매 중(결제 대기·확정)인 예매가 있는지. 만료·취소된 예매는 다시 예매를 막지 않는다(V5, ADR 0018). */
    @Query("""
            select count(r) > 0 from Reservation r
            where r.eventId = :eventId and r.memberId = :memberId
              and r.status in (io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.PENDING_PAYMENT,
                               io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.CONFIRMED)
            """)
    boolean existsActive(@Param("eventId") long eventId, @Param("memberId") long memberId);

    List<Reservation> findByEventId(Long eventId);

    /** 상태 전이. from 상태일 때만 바뀐다(0 또는 1행). 만료·결제 승인·취소가 겹쳐도 한쪽만 이긴다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Reservation r set r.status = :to where r.id = :id and r.status = :from")
    int transition(@Param("id") long id, @Param("from") ReservationStatus from, @Param("to") ReservationStatus to);

    /** 결제 기한이 지난 PENDING_PAYMENT만 EXPIRED로 바꾼다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Reservation r set r.status = io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.EXPIRED "
            + "where r.id = :id "
            + "and r.status = io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.PENDING_PAYMENT "
            + "and r.expiresAt < :now")
    int expireIfDue(@Param("id") long id, @Param("now") LocalDateTime now);

    /** 만료 대상. (status, expires_at) 인덱스를 탄다. */
    @Query("select r.id from Reservation r "
            + "where r.status = io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.PENDING_PAYMENT "
            + "and r.expiresAt < :now order by r.expiresAt")
    List<Long> findExpiredIds(@Param("now") LocalDateTime now, Limit limit);

    /** 판매된 것으로 보는 수량 합(결제 대기 + 확정). */
    @Query("select coalesce(sum(r.quantity), 0) from Reservation r where r.ticketGradeId = :gradeId "
            + "and r.status in (io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.PENDING_PAYMENT, "
            + "io.github.yho7177.ticketrush.domain.reservation.ReservationStatus.CONFIRMED)")
    long activeQuantity(@Param("gradeId") long gradeId);
}
