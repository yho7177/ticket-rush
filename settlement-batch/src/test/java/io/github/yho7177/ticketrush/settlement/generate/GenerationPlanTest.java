package io.github.yho7177.ticketrush.settlement.generate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;

import io.github.yho7177.ticketrush.settlement.generate.GenerationPlan.Sale;
import org.junit.jupiter.api.Test;

class GenerationPlanTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);
    private final GenerationPlan plan = new GenerationPlan(DAY, 42, 3_000_000, 1_000, 10_000, 1_000_000);

    @Test
    void 같은_시드면_같은_행_다른_시드면_다른_행() {
        GenerationPlan same = new GenerationPlan(DAY, 42, 3_000_000, 1_000, 10_000, 1_000_000);
        GenerationPlan other = new GenerationPlan(DAY, 43, 3_000_000, 1_000, 10_000, 1_000_000);

        assertThat(same.sale(123_456)).isEqualTo(plan.sale(123_456));
        assertThat(same.organizer(7)).isEqualTo(plan.organizer(7));
        assertThat(other.sale(123_456)).isNotEqualTo(plan.sale(123_456));
    }

    @Test
    void 기획사_수수료율은_5에서_15퍼센트() {
        Set<BigDecimal> rates = new HashSet<>();
        for (long id = 1; id <= 1_000; id++) {
            BigDecimal rate = plan.organizer(id).platformFeeRate();
            assertThat(rate).isBetween(new BigDecimal("0.0500"), new BigDecimal("0.1500"));
            rates.add(rate);
        }
        assertThat(rates).hasSizeGreaterThan(400);
    }

    @Test
    void 공연의_절반쯤이_앞_5퍼센트_기획사에_몰린다() {
        long hot = LongStream.rangeClosed(1, 10_000).filter(id -> plan.event(id).organizerId() <= 50).count();
        // 절반 + 나머지 절반 중 5%
        assertThat(hot).isBetween(5_000L, 5_600L);
    }

    @Test
    void 한_공연_안에서_회원이_겹치지_않는다() {
        Map<Long, Set<Long>> membersByEvent = new HashMap<>();
        for (long id = 1; id <= 3_000_000; id += 1) {
            Sale s = plan.sale(id);
            if (s.eventId() <= 20) {
                assertThat(membersByEvent.computeIfAbsent(s.eventId(), k -> new HashSet<>()).add(s.memberId())).isTrue();
            }
        }
        assertThat(membersByEvent.get(1L)).hasSize(300);
    }

    @Test
    void 예매와_승인은_그날_안에_있고_환불은_승인_뒤() {
        int refunds = 0;
        int late = 0;
        for (long id = 1; id <= 200_000; id++) {
            Sale s = plan.sale(id);
            assertThat(s.reservedAt().toLocalDate()).isEqualTo(DAY);
            assertThat(s.approvedAt().toLocalDate()).isEqualTo(DAY);
            assertThat(s.approvedAt()).isAfter(s.reservedAt());
            assertThat(s.amount()).isEqualTo(plan.grade(s.gradeId()).price() * s.quantity());
            if (s.refunded()) {
                refunds++;
                assertThat(s.refundedAt()).isAfter(s.approvedAt());
                if (s.refundedAt().toLocalDate().isAfter(DAY)) {
                    late++;
                    assertThat(s.refundedAt().toLocalDate()).isBefore(DAY.plusDays(4));
                }
            }
        }
        assertThat(refunds / 200_000.0).isBetween(0.028, 0.032);
        assertThat(late / (double) refunds).isBetween(0.17, 0.23);
    }

    @Test
    void 등급_재고는_예상_판매량보다_넉넉하다() {
        // 공연당 300건 × S 50% × 최대 2장 = 300장 < 재고
        assertThat(plan.grade(3).name()).isEqualTo("S");
        assertThat(plan.grade(3).totalQuantity()).isGreaterThan(300);
        assertThat(plan.grade(3).eventId()).isEqualTo(1);
        assertThat(plan.grade(4).eventId()).isEqualTo(2);
    }

    @Test
    void 거래_번호는_날짜와_결제_id로_정해진다() {
        assertThat(plan.pgTxId(42)).isEqualTo("pg_20261130_000000042");
        assertThat(plan.refundTxId(42)).isEqualTo("pgc_20261130_000000042");
    }

    @Test
    void 공연당_예매가_회원_수보다_많으면_만들지_않는다() {
        assertThatThrownBy(() -> new GenerationPlan(DAY, 1, 1_000, 1, 1, 999))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
