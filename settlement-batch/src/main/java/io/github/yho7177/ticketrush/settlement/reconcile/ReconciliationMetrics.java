package io.github.yho7177.ticketrush.settlement.reconcile;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 운영자 알림용 지표. Prometheus 규칙(infra/prometheus/rules/settlement.yml)이 halted 증가를 경보로 띄운다.
 * <ul>
 *   <li>{@code settlement_reconciliation_halted_total}: 불일치가 기준을 넘어 정산 전에 멈춘 횟수</li>
 *   <li>{@code settlement_reconciliation_mismatch_ratio}: 마지막 판정의 불일치 비율</li>
 *   <li>{@code settlement_reconciliation_results{type}}: 마지막 판정의 유형별 건수</li>
 * </ul>
 * 지표는 떠 있는 서버에서 돌린 Job만 수집된다. 명령줄로 한 번 돌린 Job은 로그와 BATCH 테이블에만 남는다(ADR 0024).
 */
@Component
public class ReconciliationMetrics {

    private final Counter halted;
    private final AtomicLong ratioPpm = new AtomicLong();
    private final Map<ReconciliationResultType, AtomicLong> results = new EnumMap<>(ReconciliationResultType.class);

    public ReconciliationMetrics(MeterRegistry registry) {
        this.halted = Counter.builder("settlement.reconciliation.halted")
                .description("불일치 비율이 기준을 넘어 정산 전에 멈춘 대사 횟수")
                .register(registry);
        Gauge.builder("settlement.reconciliation.mismatch.ratio", ratioPpm, v -> v.get() / 1_000_000.0)
                .description("마지막 대사의 불일치 비율")
                .register(registry);
        for (ReconciliationResultType type : ReconciliationResultType.values()) {
            AtomicLong value = new AtomicLong();
            results.put(type, value);
            Gauge.builder("settlement.reconciliation.results", value, AtomicLong::get)
                    .tag("type", type.name())
                    .description("마지막 대사의 유형별 건수")
                    .register(registry);
        }
    }

    void record(ReconciliationSummary summary, boolean halt) {
        summary.counts().forEach((type, n) -> results.get(type).set(n));
        ratioPpm.set(summary.mismatchRatio().movePointRight(6).longValue());
        if (halt) {
            halted.increment();
        }
    }
}
