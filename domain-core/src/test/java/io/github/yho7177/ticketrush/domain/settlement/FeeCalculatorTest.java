package io.github.yho7177.ticketrush.domain.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FeeCalculatorTest {

    private static final BigDecimal RATE_5 = new BigDecimal("0.05");
    private static final BigDecimal RATE_7 = new BigDecimal("0.07");
    private static final BigDecimal RATE_15 = new BigDecimal("0.15");

    @Nested
    class 플랫폼_수수료 {

        @Test
        void 원_미만은_버린다_10001원의_7퍼센트는_700원() {
            // 10,001 × 0.07 = 700.07
            assertThat(FeeCalculator.platformFee(10_001, RATE_7)).isEqualTo(700);
        }

        @Test
        void 결제금액이_0원이면_수수료도_0원() {
            assertThat(FeeCalculator.platformFee(0, RATE_7)).isZero();
        }

        @ParameterizedTest(name = "{0}원 × 5% = {1}원")
        @CsvSource({
                "19, 0",        // 0.95 → 0
                "20, 1",        // 1.00 → 1
                "39, 1",        // 1.95 → 1
                "100000, 5000"  // 나누어떨어짐
        })
        void 수수료율_5퍼센트_경계(long amount, long expected) {
            assertThat(FeeCalculator.platformFee(amount, RATE_5)).isEqualTo(expected);
        }

        @ParameterizedTest(name = "{0}원 × 15% = {1}원")
        @CsvSource({
                "6, 0",          // 0.90 → 0
                "7, 1",          // 1.05 → 1
                "13, 1",         // 1.95 → 1
                "100000, 15000"  // 나누어떨어짐
        })
        void 수수료율_15퍼센트_경계(long amount, long expected) {
            assertThat(FeeCalculator.platformFee(amount, RATE_15)).isEqualTo(expected);
        }

        @Test
        void 반올림이_아니라_내림이다() {
            // 99 × 0.15 = 14.85 → 반올림이면 15, 내림이면 14
            assertThat(FeeCalculator.platformFee(99, RATE_15)).isEqualTo(14);
        }

        @Test
        void 수수료율이_0이면_수수료도_0원() {
            assertThat(FeeCalculator.platformFee(10_000, BigDecimal.ZERO)).isZero();
        }

        @Test
        void 큰_금액도_정확하다() {
            // 10억 1원 × 7% = 70,000,000.07
            assertThat(FeeCalculator.platformFee(1_000_000_001L, RATE_7)).isEqualTo(70_000_000L);
        }
    }

    @Nested
    class 지급액 {

        @Test
        void 결제금액에서_플랫폼_수수료와_PG_수수료를_뺀다() {
            // 10,001 − 700 − 330 = 8,971
            assertThat(FeeCalculator.payout(10_001, RATE_7, 330)).isEqualTo(8_971);
        }

        @Test
        void 결제금액이_0원이고_PG_수수료도_0원이면_0원() {
            assertThat(FeeCalculator.payout(0, RATE_7, 0)).isZero();
        }

        @Test
        void 수수료율_5퍼센트와_15퍼센트() {
            assertThat(FeeCalculator.payout(100_000, RATE_5, 2_000)).isEqualTo(93_000);
            assertThat(FeeCalculator.payout(100_000, RATE_15, 2_000)).isEqualTo(83_000);
        }

        @Test
        void PG_수수료가_남은_금액과_같으면_지급액은_0원() {
            // 100 − 5 − 95 = 0
            assertThat(FeeCalculator.payout(100, RATE_5, 95)).isZero();
        }
    }

    @Nested
    class 잘못된_입력 {

        @Test
        void 결제금액이_음수면_예외() {
            assertThatThrownBy(() -> FeeCalculator.platformFee(-1, RATE_7))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("paymentAmount");
            assertThatThrownBy(() -> FeeCalculator.payout(-1, RATE_7, 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("paymentAmount");
        }

        @Test
        void PG_수수료가_음수면_예외() {
            assertThatThrownBy(() -> FeeCalculator.payout(10_000, RATE_7, -1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("pgFee");
        }

        @Test
        void PG_수수료가_남은_금액보다_크면_예외_음수_지급액_금지() {
            // 100 − 5 = 95 < 96
            assertThatThrownBy(() -> FeeCalculator.payout(100, RATE_5, 96))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("pgFee");
            assertThatThrownBy(() -> FeeCalculator.payout(0, RATE_7, 1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("pgFee");
        }

        @Test
        void 수수료율이_null이면_예외() {
            assertThatThrownBy(() -> FeeCalculator.platformFee(10_000, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null");
            assertThatThrownBy(() -> FeeCalculator.payout(10_000, null, 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("null");
        }

        @ParameterizedTest(name = "수수료율 {0}")
        @CsvSource({"-0.01", "1", "1.5"})
        void 수수료율이_0_이상_1_미만이_아니면_예외(String rate) {
            assertThatThrownBy(() -> FeeCalculator.platformFee(10_000, new BigDecimal(rate)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("feeRate");
        }
    }
}
