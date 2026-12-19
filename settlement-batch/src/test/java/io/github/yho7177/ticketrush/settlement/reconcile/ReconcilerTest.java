package io.github.yho7177.ticketrush.settlement.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import org.junit.jupiter.api.Test;

class ReconcilerTest {

    static final LocalDate D = LocalDate.of(2026, 11, 30);
    static final LocalDateTime SAME_DAY = D.atTime(20, 0);
    static final LocalDateTime NEXT_DAY = D.plusDays(1).atTime(9, 0);

    static Reconciler.PgSideRow pg(long pgAmount, boolean pgCancelled, Long ourAmount, String ourStatus,
                                   LocalDateTime cancelledAt) {
        return new Reconciler.PgSideRow("pg_1", 1, pgAmount, pgCancelled, ourAmount == null ? null : 1L, ourAmount,
                ourStatus, cancelledAt);
    }

    @Test
    void 금액_상태가_같으면_MATCHED() {
        ReconciliationResult r = Reconciler.pgSide(pg(10_000, false, 10_000L, "APPROVED", null), D);
        assertThat(r.type()).isEqualTo(ReconciliationResultType.MATCHED);
        assertThat(r.detail()).isNull();
    }

    @Test
    void 같은_날_환불하고_PG도_같은_날_취소했으면_MATCHED() {
        assertThat(Reconciler.pgSide(pg(10_000, true, 10_000L, "CANCELLED", SAME_DAY), D).type())
                .isEqualTo(ReconciliationResultType.MATCHED);
    }

    @Test
    void 다음_날_환불은_D일_끝에_승인_상태라_MATCHED() {
        ReconciliationResult r = Reconciler.pgSide(pg(10_000, false, 10_000L, "CANCELLED", NEXT_DAY), D);
        assertThat(r.type()).isEqualTo(ReconciliationResultType.MATCHED);
        assertThat(r.ourStatus()).isEqualTo("APPROVED");
    }

    @Test
    void 자정_정각_환불은_다음_날이다() {
        assertThat(Reconciler.ourStatusAtEndOf(D, "CANCELLED", D.plusDays(1).atStartOfDay())).isEqualTo("APPROVED");
        assertThat(Reconciler.ourStatusAtEndOf(D, "CANCELLED", D.atTime(23, 59, 59, 999_999_000))).isEqualTo("CANCELLED");
    }

    @Test
    void 우리_결제가_없으면_MISSING_IN_OURS() {
        ReconciliationResult r = Reconciler.pgSide(pg(50_000, false, null, null, null), D);
        assertThat(r.type()).isEqualTo(ReconciliationResultType.MISSING_IN_OURS);
        assertThat(r.paymentId()).isNull();
        assertThat(r.ourAmount()).isNull();
        assertThat(r.ourStatus()).isNull();
        assertThat(r.pgStatus()).isEqualTo("APPROVED");
    }

    @Test
    void 금액이_다르면_상태가_달라도_AMOUNT_MISMATCH() {
        ReconciliationResult r = Reconciler.pgSide(pg(12_900, true, 10_000L, "APPROVED", null), D);
        assertThat(r.type()).isEqualTo(ReconciliationResultType.AMOUNT_MISMATCH);
        assertThat(r.detail()).isEqualTo("PG 금액이 2,900원 많음");
        assertThat(Reconciler.pgSide(pg(9_900, false, 10_000L, "APPROVED", null), D).detail())
                .isEqualTo("PG 금액이 100원 적음");
    }

    @Test
    void 상태가_다르면_STATUS_MISMATCH() {
        assertThat(Reconciler.pgSide(pg(10_000, true, 10_000L, "APPROVED", null), D))
                .extracting(ReconciliationResult::type, ReconciliationResult::ourStatus, ReconciliationResult::pgStatus)
                .containsExactly(ReconciliationResultType.STATUS_MISMATCH, "APPROVED", "CANCELLED");
        assertThat(Reconciler.pgSide(pg(10_000, false, 10_000L, "CANCELLED", SAME_DAY), D))
                .extracting(ReconciliationResult::type, ReconciliationResult::ourStatus, ReconciliationResult::pgStatus)
                .containsExactly(ReconciliationResultType.STATUS_MISMATCH, "CANCELLED", "APPROVED");
    }

    @Test
    void PG는_승인했는데_우리가_FAILED로_남겼으면_STATUS_MISMATCH() {
        ReconciliationResult r = Reconciler.pgSide(pg(10_000, false, 10_000L, "FAILED", null), D);
        assertThat(r.type()).isEqualTo(ReconciliationResultType.STATUS_MISMATCH);
        assertThat(r.detail()).isEqualTo("우리 FAILED, PG APPROVED");
    }

    @Test
    void 우리_쪽에만_있으면_MISSING_IN_PG() {
        ReconciliationResult r = Reconciler.ourSide(new Reconciler.OurSideRow(7, "pg_7", 10_000, "CANCELLED", NEXT_DAY), D);
        assertThat(r).extracting(ReconciliationResult::type, ReconciliationResult::ourStatus, ReconciliationResult::pgAmount)
                .containsExactly(ReconciliationResultType.MISSING_IN_PG, "APPROVED", null);
        assertThatThrownBy(() -> Reconciler.ourSide(new Reconciler.OurSideRow(8, null, 1, "APPROVED", null), D))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 불일치_비율이_정확히_기준이면_통과하고_넘으면_멈춘다() {
        BigDecimal onePercent = new BigDecimal("0.01");
        ReconciliationSummary exactly = ReconciliationSummary.of(Map.of(
                ReconciliationResultType.MATCHED, 990L, ReconciliationResultType.MISSING_IN_PG, 10L));
        ReconciliationSummary over = ReconciliationSummary.of(Map.of(
                ReconciliationResultType.MATCHED, 989L, ReconciliationResultType.MISSING_IN_PG, 11L));

        assertThat(exactly.mismatchRatio()).isEqualByComparingTo("0.01");
        assertThat(exactly.exceeds(onePercent)).isFalse();
        assertThat(over.exceeds(onePercent)).isTrue();
        // 결과가 하나도 없는 날(거래 없음)은 멈추지 않는다
        assertThat(ReconciliationSummary.of(Map.of()).exceeds(onePercent)).isFalse();
    }
}
