package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import org.springframework.stereotype.Component;

/** 이름 → 전략. 설정(ticketing.stock.strategy)에 없는 이름이면 기동 시 실패한다. */
@Component
public class StockStrategies {

    private final Map<String, StockDecreaseStrategy> byName;
    private final StockDecreaseStrategy configured;

    StockStrategies(List<StockDecreaseStrategy> strategies, TicketingProperties properties) {
        this.byName = strategies.stream()
                .collect(Collectors.toUnmodifiableMap(StockDecreaseStrategy::name, Function.identity()));
        this.configured = get(properties.stock().strategy());
    }

    public StockDecreaseStrategy configured() {
        return configured;
    }

    public StockDecreaseStrategy get(String name) {
        StockDecreaseStrategy strategy = byName.get(name);
        if (strategy == null) {
            throw new IllegalArgumentException("알 수 없는 재고 전략: " + name + " (가능: " + byName.keySet() + ")");
        }
        return strategy;
    }
}
