package io.github.yho7177.ticketrush.ticketing.payment;

import java.util.Map;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.ticketing.member.CurrentMemberId;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PaymentResponse;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.PgWebhook;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.RefundRequest;
import io.github.yho7177.ticketrush.ticketing.payment.PaymentDtos.RefundResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 결제·환불·PG 웹훅. 결제·환불은 Idempotency-Key를 받는다(IdempotencyFilter가 첫 응답을 24시간 돌려준다).
 */
@RestController
public class PaymentController {

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    /** 승인되면 200, PG 결과를 아직 모르면(타임아웃) 202 + status READY */
    @PostMapping("/api/reservations/{reservationId}/payments")
    ResponseEntity<PaymentResponse> pay(@PathVariable long reservationId, @CurrentMemberId long memberId) {
        PaymentResponse response = service.pay(reservationId, memberId);
        return ResponseEntity.status(response.status() == PaymentStatus.READY ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(response);
    }

    @GetMapping("/api/reservations/{reservationId}/payment")
    PaymentResponse find(@PathVariable long reservationId, @CurrentMemberId long memberId) {
        return service.find(reservationId, memberId);
    }

    @PostMapping("/api/payments/{paymentId}/refunds")
    ResponseEntity<RefundResponse> refund(@PathVariable long paymentId, @CurrentMemberId long memberId,
                                          @RequestBody(required = false) RefundRequest request) {
        RefundResponse refund = service.refund(paymentId, memberId, request == null ? null : request.reason());
        return ResponseEntity.status(HttpStatus.CREATED).body(refund);
    }

    /** mock-pg 승인 웹훅. 같은 웹훅이 두 번 와도 200(두 번째는 ALREADY_APPLIED). 서명 검증은 하지 않는다(가짜 PG). */
    @PostMapping("/api/pg/webhooks")
    Map<String, String> webhook(@RequestBody PgWebhook hook) {
        return Map.of("result", service.webhook(hook).name());
    }
}
