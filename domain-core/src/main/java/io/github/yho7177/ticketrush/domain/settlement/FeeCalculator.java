package io.github.yho7177.ticketrush.domain.settlement;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 정산 금액 계산.
 *
 * <pre>
 * 플랫폼 수수료 = ⌊결제금액 × 수수료율⌋   (원 미만 절사, RoundingMode.DOWN)
 * 지급액       = 결제금액 − 플랫폼 수수료 − PG 수수료
 * </pre>
 *
 * 금액은 원 단위 long, 수수료율은 BigDecimal(0.07 = 7%)이다. 상태가 없으므로 static 메서드만 둔다.
 */
public final class FeeCalculator {

    private FeeCalculator() {
    }

    /**
     * 플랫폼 수수료. 원 미만은 버린다 (10,001원 × 7% = 700.07원 → 700원).
     *
     * @param paymentAmount 결제금액(원), 0 이상
     * @param feeRate       수수료율, 0 이상 1 미만 (DB의 ck_organizer_fee_rate와 같은 범위)
     */
    public static long platformFee(long paymentAmount, BigDecimal feeRate) {
        requireNonNegative(paymentAmount, "paymentAmount");
        requireValidRate(feeRate);
        return BigDecimal.valueOf(paymentAmount)
                .multiply(feeRate)
                .setScale(0, RoundingMode.DOWN)
                .longValueExact();
    }

    /**
     * 기획사 지급액.
     *
     * @param paymentAmount 결제금액(원), 0 이상
     * @param feeRate       수수료율, 0 이상 1 미만
     * @param pgFee         PG 수수료(원), 0 이상
     * @return 결제금액 − 플랫폼 수수료 − PG 수수료 (0 이상)
     * @throws IllegalArgumentException PG 수수료가 (결제금액 − 플랫폼 수수료)보다 크면.
     *         결제 한 건에서 지급액이 음수면 데이터 오류다. 정산 합계가 음수가 되는 경우(환불이 많은 날)는
     *         계산기가 아니라 REFUND 행과 다음 정산 차감으로 다룬다.
     */
    public static long payout(long paymentAmount, BigDecimal feeRate, long pgFee) {
        requireNonNegative(pgFee, "pgFee");
        long afterPlatformFee = paymentAmount - platformFee(paymentAmount, feeRate);
        if (pgFee > afterPlatformFee) {
            throw new IllegalArgumentException(
                    "pgFee(" + pgFee + ")가 결제금액 − 플랫폼 수수료(" + afterPlatformFee + ")보다 큽니다");
        }
        return afterPlatformFee - pgFee;
    }

    private static void requireNonNegative(long amount, String name) {
        if (amount < 0) {
            throw new IllegalArgumentException(name + "는 0 이상이어야 합니다: " + amount);
        }
    }

    private static void requireValidRate(BigDecimal feeRate) {
        if (feeRate == null) {
            throw new IllegalArgumentException("feeRate는 null일 수 없습니다");
        }
        if (feeRate.signum() < 0 || feeRate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("feeRate는 0 이상 1 미만이어야 합니다: " + feeRate);
        }
    }
}
