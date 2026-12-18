package io.github.yho7177.ticketrush.mockpg;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Service;

/** 승인·조회·취소. 거래는 메모리에 두고, 확정된 승인·취소만 CSV로 남긴다. */
@Service
public class PgService {

    /** 승인 결과 */
    public sealed interface Approval {
        record Approved(PgTransaction tx, Duration respondAfter) implements Approval {}
        record Declined(PgTransaction tx) implements Approval {}
        record Duplicate(PgTransaction existing) implements Approval {}
    }

    private final Map<Long, PgTransaction> byOrder = new ConcurrentHashMap<>();
    private final Map<String, Long> orderByTxId = new ConcurrentHashMap<>();
    private final MockPgProperties properties;
    private final PgFileWriter files;
    private final WebhookSender webhooks;
    private final Clock clock;

    public PgService(MockPgProperties properties, PgFileWriter files, WebhookSender webhooks, Clock clock) {
        this.properties = properties;
        this.files = files;
        this.webhooks = webhooks;
        this.clock = clock;
    }

    public Approval approve(long orderId, long amount) {
        // 같은 주문이 처리 중이거나 이미 승인·취소됐으면 거절한다. 거절(FAILED)된 주문은 다시 시도할 수 있다
        PgTransaction[] previous = new PgTransaction[1];
        PgTransaction slot = byOrder.compute(orderId, (id, existing) -> {
            if (existing != null && !existing.status().equals("FAILED")) {
                previous[0] = existing;
                return existing;
            }
            return PgTransaction.processing(orderId, amount);
        });
        if (previous[0] != null) {
            return new Approval.Duplicate(slot);
        }

        sleep(randomDelay());
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (random.nextDouble() < properties.failureRate()) {
            PgTransaction failed = slot.failed("CARD_DECLINED");
            byOrder.put(orderId, failed);
            return new Approval.Declined(failed);
        }

        String pgTxId = "pg_" + UUID.randomUUID().toString().replace("-", "");
        PgTransaction approved = slot.approved(pgTxId, fee(amount), LocalDateTime.now(clock));
        byOrder.put(orderId, approved);
        orderByTxId.put(pgTxId, orderId);
        files.approved(approved);
        webhooks.approved(approved);
        Duration respondAfter = random.nextDouble() < properties.timeoutRate() ? properties.timeoutDelay() : Duration.ZERO;
        return new Approval.Approved(approved, respondAfter);
    }

    public Optional<PgTransaction> findByOrder(long orderId) {
        return Optional.ofNullable(byOrder.get(orderId));
    }

    public Optional<PgTransaction> findByTxId(String pgTxId) {
        Long orderId = orderByTxId.get(pgTxId);
        return orderId == null ? Optional.empty() : findByOrder(orderId);
    }

    /**
     * 전액 취소. 이미 취소된 거래면 처음 취소 결과를 그대로 돌려준다(멱등).
     *
     * @return 취소된 거래. 승인 상태가 아니면 empty
     */
    public Optional<PgTransaction> cancel(String pgTxId) {
        Long orderId = orderByTxId.get(pgTxId);
        if (orderId == null) {
            return Optional.empty();
        }
        boolean[] newlyCancelled = new boolean[1];
        PgTransaction result = byOrder.computeIfPresent(orderId, (id, tx) -> {
            if (tx.status().equals("APPROVED")) {
                newlyCancelled[0] = true;
                return tx.cancelled("pgc_" + UUID.randomUUID().toString().replace("-", ""), LocalDateTime.now(clock));
            }
            return tx;
        });
        if (result == null || !result.status().equals("CANCELLED")) {
            return Optional.empty();
        }
        if (newlyCancelled[0]) {
            files.cancelled(result);
        }
        return Optional.of(result);
    }

    long fee(long amount) {
        return BigDecimal.valueOf(amount).multiply(properties.feeRate()).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    private Duration randomDelay() {
        long min = properties.delayMin().toMillis();
        long max = Math.max(min, properties.delayMax().toMillis());
        return Duration.ofMillis(min == max ? min : ThreadLocalRandom.current().nextLong(min, max + 1));
    }

    static void sleep(Duration d) {
        if (d.isZero()) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
