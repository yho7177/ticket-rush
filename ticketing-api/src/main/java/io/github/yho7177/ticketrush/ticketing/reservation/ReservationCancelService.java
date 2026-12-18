package io.github.yho7177.ticketrush.ticketing.reservation;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentRepository;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResponse;
import org.springframework.stereotype.Service;

/**
 * 결제 전 취소. 결제를 진행 중이면 거절하고(결과를 모르는 채로 좌석을 풀면 승인 뒤 자동 취소가 필요해진다),
 * 결제한 예매는 환불 API로 보낸다.
 */
@Service
public class ReservationCancelService {

    private final ReservationRepository reservations;
    private final PaymentRepository payments;
    private final ReservationLifecycle lifecycle;

    public ReservationCancelService(ReservationRepository reservations, PaymentRepository payments,
                                    ReservationLifecycle lifecycle) {
        this.reservations = reservations;
        this.payments = payments;
        this.lifecycle = lifecycle;
    }

    public ReservationResponse cancel(long reservationId, long memberId) {
        Reservation r = owned(reservationId, memberId);
        if (r.getStatus() == ReservationStatus.CANCELLED) {
            return ReservationResponse.from(r); // 이미 취소됨(멱등)
        }
        if (r.getStatus() != ReservationStatus.PENDING_PAYMENT) {
            throw new BusinessException(ErrorCode.RESERVATION_NOT_CANCELLABLE);
        }
        if (payments.findByReservationId(reservationId).filter(p -> p.getStatus() == PaymentStatus.READY).isPresent()) {
            throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        }
        if (!lifecycle.cancelPending(reservationId)) {
            // 그 사이 결제 승인·만료가 먼저 이겼다
            Reservation now = owned(reservationId, memberId);
            if (now.getStatus() != ReservationStatus.CANCELLED) {
                throw new BusinessException(ErrorCode.RESERVATION_NOT_CANCELLABLE);
            }
        }
        return ReservationResponse.from(owned(reservationId, memberId));
    }

    private Reservation owned(long reservationId, long memberId) {
        return reservations.findById(reservationId)
                .filter(r -> r.getMemberId() == memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
    }
}
