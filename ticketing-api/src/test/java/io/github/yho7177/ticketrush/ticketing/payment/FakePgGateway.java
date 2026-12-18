package io.github.yho7177.ticketrush.ticketing.payment;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** 테스트용 PG. 모드로 승인 결과를 정하고, 호출 횟수를 센다. */
@Primary
@Component
public class FakePgGateway implements PgGateway {

    public enum Mode {
        APPROVE,
        DECLINE,
        /** PG는 승인했지만 응답이 타임아웃 */
        TIMEOUT_APPROVED,
        /** 요청이 PG에 닿지 않고 타임아웃(PG에 거래 없음) */
        TIMEOUT_MISSING
    }

    private final Map<Long, PgTransactionView> byOrder = new ConcurrentHashMap<>();
    private final Map<String, Long> orderByTx = new ConcurrentHashMap<>();
    public final AtomicInteger approveCalls = new AtomicInteger();
    public final AtomicInteger cancelCalls = new AtomicInteger();
    private volatile Mode mode = Mode.APPROVE;
    private volatile boolean unavailable;

    public void reset() {
        byOrder.clear();
        orderByTx.clear();
        approveCalls.set(0);
        cancelCalls.set(0);
        mode = Mode.APPROVE;
        unavailable = false;
    }

    public void mode(Mode mode) {
        this.mode = mode;
    }

    public void unavailable(boolean unavailable) {
        this.unavailable = unavailable;
    }

    /** 가맹점 모르게 PG에서 승인된 상태를 만든다(웹훅 테스트용). */
    public synchronized PgTransactionView approveDirectly(long orderId, long amount) {
        PgTransactionView tx = new PgTransactionView(orderId, "pg_" + UUID.randomUUID(), amount, "APPROVED",
                LocalDateTime.now(), null, null);
        byOrder.put(orderId, tx);
        orderByTx.put(tx.pgTxId(), orderId);
        return tx;
    }

    @Override
    public ApproveResult approve(long orderId, long amount) {
        approveCalls.incrementAndGet();
        return switch (mode) {
            case APPROVE -> {
                PgTransactionView tx = approveDirectly(orderId, amount);
                yield new ApproveResult.Approved(tx.pgTxId(), tx.approvedAt());
            }
            case DECLINE -> new ApproveResult.Declined("테스트 거절");
            case TIMEOUT_APPROVED -> {
                approveDirectly(orderId, amount);
                yield new ApproveResult.Unknown("테스트 타임아웃");
            }
            case TIMEOUT_MISSING -> new ApproveResult.Unknown("테스트 타임아웃");
        };
    }

    @Override
    public Optional<PgTransactionView> find(long orderId) {
        if (unavailable) {
            throw new PgUnavailableException("테스트: PG 연결 불가", null);
        }
        return Optional.ofNullable(byOrder.get(orderId));
    }

    @Override
    public synchronized CancelResult cancel(String pgTxId) {
        cancelCalls.incrementAndGet();
        if (unavailable) {
            throw new PgUnavailableException("테스트: PG 연결 불가", null);
        }
        Long orderId = orderByTx.get(pgTxId);
        if (orderId == null) {
            throw new PgRejectedException("없는 거래");
        }
        PgTransactionView tx = byOrder.get(orderId);
        if (tx.status().equals("APPROVED")) {
            tx = new PgTransactionView(orderId, pgTxId, tx.amount(), "CANCELLED", tx.approvedAt(),
                    "pgc_" + UUID.randomUUID(), LocalDateTime.now());
            byOrder.put(orderId, tx);
        }
        return new CancelResult(tx.cancelTxId(), tx.cancelledAt());
    }

    /** PG 쪽에서 실제로 취소된 거래 수 */
    public long cancelledAtPg() {
        return byOrder.values().stream().filter(t -> t.status().equals("CANCELLED")).count();
    }
}
