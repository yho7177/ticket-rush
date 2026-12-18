package io.github.yho7177.ticketrush.ticketing.reservation;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 예매 결과별 건수. Prometheus에서는 {@code ticketing_reservation_results_total{result, strategy}}.
 * result: CREATED(새 예매), REPLAYED(같은 Idempotency-Key 재전달), 에러 코드(SOLD_OUT 등), ERROR(예상 못 한 예외).
 */
@Component
public class ReservationMetrics {

    static final String NAME = "ticketing.reservation.results";

    private final MeterRegistry registry;

    public ReservationMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void record(String strategy, String result) {
        Counter.builder(NAME)
                .description("예매 요청 결과별 건수")
                .tag("strategy", strategy)
                .tag("result", result)
                .register(registry)
                .increment();
    }
}
