package io.github.yho7177.ticketrush.mockpg;

import java.util.Map;

import io.github.yho7177.ticketrush.mockpg.PgService.Approval;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 가짜 PG API.
 * <ul>
 *   <li>POST /v1/payments: 승인. 200 승인, 402 거절, 409 같은 주문 번호가 처리 중·승인·취소됨</li>
 *   <li>GET /v1/payments?orderId=: 주문 번호로 조회(타임아웃 뒤 확인용). 없으면 404</li>
 *   <li>POST /v1/payments/{pgTxId}/cancel: 전액 취소. 이미 취소됐으면 같은 결과(200)</li>
 * </ul>
 */
@RestController
@RequestMapping("/v1/payments")
public class PgController {

    public record ApproveRequest(long orderId, long amount) {
    }

    private final PgService service;

    public PgController(PgService service) {
        this.service = service;
    }

    @PostMapping
    ResponseEntity<?> approve(@RequestBody ApproveRequest request) {
        if (request.amount() <= 0) {
            return ResponseEntity.badRequest().body(Map.of("code", "INVALID_AMOUNT"));
        }
        Approval result = service.approve(request.orderId(), request.amount());
        return switch (result) {
            case Approval.Approved a -> {
                PgService.sleep(a.respondAfter());
                yield ResponseEntity.ok(a.tx());
            }
            case Approval.Declined d -> ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(d.tx());
            case Approval.Duplicate d -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("code", "DUPLICATE_ORDER", "status", d.existing().status()));
        };
    }

    @GetMapping
    ResponseEntity<PgTransaction> find(@RequestParam long orderId) {
        return ResponseEntity.of(service.findByOrder(orderId));
    }

    @PostMapping("/{pgTxId}/cancel")
    ResponseEntity<?> cancel(@PathVariable String pgTxId) {
        return service.cancel(pgTxId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> service.findByTxId(pgTxId).isPresent()
                        ? ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "NOT_CANCELLABLE"))
                        : ResponseEntity.notFound().build());
    }
}
