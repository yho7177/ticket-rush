package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.Clock;
import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationLifecycle;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 스케줄 작업.
 * <ul>
 *   <li>만료(1분): 결제 기한이 지난 PENDING_PAYMENT → EXPIRED, 재고 반환. 결제 승인과 겹쳐도 조건부 UPDATE라 한쪽만 이긴다.</li>
 *   <li>결제 복구(30초): 오래 READY인 결제를 PG 조회로 확정, 예매가 죽은 승인 결제를 다시 자동 취소.</li>
 * </ul>
 * 앱이 여러 대여도 조건부 UPDATE라 같은 건을 두 번 처리하지 않는다(중복 조회는 생긴다).
 */
@Component
public class PaymentJobs {

    private static final Logger log = LoggerFactory.getLogger(PaymentJobs.class);

    private final ReservationRepository reservations;
    private final ReservationLifecycle lifecycle;
    private final PaymentRepository payments;
    private final PaymentService paymentService;
    private final TicketingProperties properties;
    private final Clock clock;

    public PaymentJobs(ReservationRepository reservations, ReservationLifecycle lifecycle, PaymentRepository payments,
                       PaymentService paymentService, TicketingProperties properties, Clock clock) {
        this.reservations = reservations;
        this.lifecycle = lifecycle;
        this.payments = payments;
        this.paymentService = paymentService;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return 만료시킨 건수 */
    @Scheduled(fixedDelayString = "${ticketing.scheduling.expiry-interval}", initialDelayString = "${ticketing.scheduling.expiry-interval}")
    public int expireReservations() {
        int expired = 0;
        for (Long id : reservations.findExpiredIds(LocalDateTime.now(clock), Limit.of(properties.jobs().batchSize()))) {
            if (lifecycle.expire(id)) {
                expired++;
            }
        }
        if (expired > 0) {
            log.info("예매 만료 {}건", expired);
        }
        return expired;
    }

    @Scheduled(fixedDelayString = "${ticketing.scheduling.payment-recovery-interval}",
            initialDelayString = "${ticketing.scheduling.payment-recovery-interval}")
    public void recoverPayments() {
        LocalDateTime now = LocalDateTime.now(clock);
        Limit limit = Limit.of(properties.jobs().batchSize());
        LocalDateTime giveUpBefore = now.minus(properties.payment().giveUpAfter());
        for (Payment p : payments.findByStatusAndCreatedAtBeforeOrderByCreatedAtAsc(PaymentStatus.READY,
                now.minus(properties.payment().recoverAfter()), limit)) {
            paymentService.resolveByLookup(p, p.getCreatedAt().isBefore(giveUpBefore));
        }
        for (Payment p : payments.findApprovedWithDeadReservation(limit)) {
            paymentService.cancelAtPg(p);
        }
    }
}
