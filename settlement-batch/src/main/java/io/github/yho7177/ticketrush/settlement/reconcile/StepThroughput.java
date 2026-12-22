package io.github.yho7177.ticketrush.settlement.reconcile;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.batch.core.listener.ItemWriteListener;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.stereotype.Component;

/**
 * Step별 처리 건수 {@code settlement_step_items_total{step}}. Grafana가 초당 증가량으로 처리 속도를 그린다.
 * 파티션 Step은 파티션을 합쳐 센다. 쓰기가 끝난 청크마다 한 번 더하므로 건별 비용은 없다.
 */
@Component
public class StepThroughput {

    private final MeterRegistry registry;

    public StepThroughput(MeterRegistry registry) {
        this.registry = registry;
    }

    public ItemWriteListener<Object> of(String stepName) {
        Counter items = Counter.builder("settlement.step.items")
                .tag("step", stepName)
                .description("야간 정산 Step이 쓴 건수")
                .register(registry);
        return new ItemWriteListener<>() {
            @Override
            public void afterWrite(Chunk<?> chunk) {
                items.increment(chunk.size());
            }
        };
    }
}
