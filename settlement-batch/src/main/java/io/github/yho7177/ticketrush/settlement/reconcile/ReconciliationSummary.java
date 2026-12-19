package io.github.yho7177.ticketrush.settlement.reconcile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.EnumMap;
import java.util.Map;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;

/**
 * 날짜 하나의 대사 결과 건수. 불일치 비율 = MATCHED가 아닌 결과 / 전체 결과.
 */
public record ReconciliationSummary(Map<ReconciliationResultType, Long> counts, long total, long mismatches) {

    public static ReconciliationSummary of(Map<ReconciliationResultType, Long> found) {
        Map<ReconciliationResultType, Long> counts = new EnumMap<>(ReconciliationResultType.class);
        for (ReconciliationResultType type : ReconciliationResultType.values()) {
            counts.put(type, found.getOrDefault(type, 0L));
        }
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        return new ReconciliationSummary(counts, total, total - counts.get(ReconciliationResultType.MATCHED));
    }

    /** 표시용 비율(소수 6자리). 판정은 {@link #exceeds}로 나눗셈 없이 한다 */
    public BigDecimal mismatchRatio() {
        return total == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(mismatches).divide(BigDecimal.valueOf(total), 6, RoundingMode.HALF_UP);
    }

    /** 불일치 / 전체 > threshold. 반올림 없이 mismatches > threshold × total로 비교해 경계(정확히 1%)가 흔들리지 않는다 */
    public boolean exceeds(BigDecimal threshold) {
        return BigDecimal.valueOf(mismatches).compareTo(threshold.multiply(BigDecimal.valueOf(total))) > 0;
    }
}
