package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/** 확정할 때의 음수 이월과 지급 표시(ADR 0033) */
@EnabledIfDockerAvailable
class SettlementCarryoverTest extends SettlementTestBase {

    @Autowired
    SettlementPayouts payouts;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void 음수는_다_뺄_때까지_다음_확정으로_넘어가고_행이_없는_날이_껴도_이어진다() throws Exception {
        calculated(D, 1, -100);
        calculated(D, 2, 500);
        calculated(D.plusDays(1), 1, 30);
        // D+2에는 기획사 1의 거래가 없다
        calculated(D.plusDays(2), 2, 700);
        calculated(D.plusDays(3), 1, 90);
        for (int day = 0; day <= 3; day++) {
            payouts.confirm(D.plusDays(day));
        }

        assertThat(carry(D, 1)).isEqualTo("0 -> 0, -100 CONFIRMED");
        assertThat(carry(D.plusDays(1), 1)).isEqualTo("-100 -> 0, -70 CONFIRMED");
        assertThat(carry(D.plusDays(3), 1)).isEqualTo("-70 -> 20, 0 CONFIRMED");
        // 다른 기획사의 음수는 섞이지 않는다
        assertThat(carry(D, 2)).isEqualTo("0 -> 500, 0 CONFIRMED");
        assertThat(carry(D.plusDays(2), 2)).isEqualTo("0 -> 700, 0 CONFIRMED");
        assertThat(carryoverCheck()).hasSize(4).allSatisfy(row -> assertThat(row).endsWith("SAME"));
    }

    @Test
    void 더_이른_날짜가_확정되지_않았으면_거절하고_늦게_돈_날짜의_음수는_다음_확정에서_뺀다() throws Exception {
        calculated(D, 1, 10);
        calculated(NEXT, 1, 50);
        assertThatThrownBy(() -> payouts.confirm(NEXT))
                .isInstanceOf(SettlementPayouts.NotPayableException.class).hasMessageContaining(D.toString());
        assertThat(carry(NEXT, 1)).isEqualTo("CALCULATED");

        payouts.confirm(D);
        payouts.confirm(NEXT);
        calculated(D.minusDays(1), 1, -40);   // 실패했던 앞 날짜가 뒤늦게 끝났다
        payouts.confirm(D.minusDays(1));
        calculated(D.plusDays(2), 1, 100);
        payouts.confirm(D.plusDays(2));

        assertThat(carry(NEXT, 1)).isEqualTo("0 -> 50, 0 CONFIRMED");
        assertThat(carry(D.plusDays(2), 1)).isEqualTo("-40 -> 60, 0 CONFIRMED");
        assertThat(carryoverCheck()).allSatisfy(row -> assertThat(row).endsWith("SAME"));
    }

    @Test
    void 다시_확정하거나_확정_도중_죽어도_한_번만_뺀다() throws Exception {
        calculated(D, 1, -100);
        calculated(NEXT, 1, 150);
        payouts.confirm(D);

        readCommitted().executeWithoutResult(tx -> {
            assertThat(payouts.confirm(NEXT)).isEqualTo(1);
            tx.setRollbackOnly();   // 커밋하기 전에 죽었다
        });
        assertThat(carry(NEXT, 1)).isEqualTo("CALCULATED");

        assertThat(payouts.confirm(NEXT)).isEqualTo(1);
        assertThat(payouts.confirm(NEXT)).isZero();
        assertThat(payouts.confirm(D)).isZero();
        assertThat(carry(NEXT, 1)).isEqualTo("-100 -> 50, 0 CONFIRMED");
        assertThat(carryoverCheck()).allSatisfy(row -> assertThat(row).endsWith("SAME"));
    }

    @Test
    void 두_날짜를_동시에_확정하면_뒤_확정이_기다렸다가_남은_음수만_뺀다() throws Exception {
        calculated(D.minusDays(1), 1, -100);
        payouts.confirm(D.minusDays(1));
        calculated(NEXT, 1, 60);
        AtomicReference<CompletableFuture<Integer>> other = new AtomicReference<>();

        readCommitted().executeWithoutResult(tx -> {
            payouts.confirm(NEXT);
            // NEXT 확정이 커밋되기 전에, 늦게 끝난 앞 날짜 D를 다른 커넥션이 만들고 확정한다
            other.set(CompletableFuture.supplyAsync(() -> {
                calculated(D, 1, 70);
                return payouts.confirm(D);
            }));
            assertThatThrownBy(() -> other.get().get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
        });

        assertThat(confirmed(other.get())).isEqualTo(1);
        assertThat(carry(NEXT, 1)).isEqualTo("-100 -> 0, -40 CONFIRMED");
        assertThat(carry(D, 1)).isEqualTo("-40 -> 30, 0 CONFIRMED");
        assertThat(carryoverCheck()).allSatisfy(row -> assertThat(row).endsWith("SAME"));
    }

    @Test
    void API로_확정하고_지급하면_환불만_있던_날의_음수가_이월로_조회된다() throws Exception {
        call("confirm", D).andExpect(status().isConflict());   // 정산 기록 없음
        run();
        run(NEXT, BatchStatus.COMPLETED);
        call("confirm", NEXT).andExpect(status().isConflict());   // D가 먼저다
        call("pay", D).andExpect(status().isConflict());          // 확정 전

        long payout = jdbc.queryForObject("SELECT SUM(payout_amount) FROM settlement WHERE settle_date = ?", Long.class, D);
        call("confirm", D).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(3))
                .andExpect(jsonPath("$.totals.finalPayout").value(payout));
        call("confirm", NEXT).andExpect(status().isOk()).andExpect(jsonPath("$.totals.finalPayout").value(0));

        mvc.perform(get("/api/admin/settlements/carryovers").param("afterOrganizerId", "2"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].organizerId").value(3))
                .andExpect(jsonPath("$.items[0].balance").value(-8_864))
                .andExpect(jsonPath("$.items[0].lastSettleDate").value(NEXT.toString()));
        mvc.perform(get("/api/admin/settlements").param("date", NEXT.toString()).param("afterOrganizerId", "2"))
                .andExpect(jsonPath("$.items[0].payoutAmount").value(-8_864))
                .andExpect(jsonPath("$.items[0].finalPayout").value(0))
                .andExpect(jsonPath("$.items[0].carryOut").value(-8_864));

        call("pay", D).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(3));
        call("pay", D).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(0));
        // 줄 돈이 없는 날은 지급 표시할 행이 없다
        call("pay", NEXT).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(0));
        assertThat(carry(NEXT, 3)).isEqualTo("0 -> 0, -8864 CONFIRMED");
        // 확정해도 payout_amount는 그대로라 7단계 검산도 통과한다
        assertThat(settlementCheck(D)).allSatisfy(row -> assertThat(row).endsWith("SAME"));
        assertThat(settlementCheck(NEXT)).allSatisfy(row -> assertThat(row).endsWith("SAME"));
        assertThat(carryoverCheck()).allSatisfy(row -> assertThat(row).endsWith("SAME"));
    }

    @Test
    void 이월_검산_SQL은_빠뜨린_이월과_두_번_뺀_이월을_찾는다() throws Exception {
        calculated(D, 1, -100);
        calculated(NEXT, 1, 150);
        payouts.confirm(D);
        payouts.confirm(NEXT);

        for (List<Integer> wrong : List.of(List.of(0, 150), List.of(-150, 0), List.of(-101, 49))) {
            jdbc.update("UPDATE settlement SET carry_in = ?, final_payout = ? WHERE settle_date = ?", wrong.get(0), wrong.get(1), NEXT);
            assertThat(carryoverCheck()).as("carry_in, final_payout = " + wrong)
                    .filteredOn(row -> row.endsWith("DIFF")).extracting(row -> row.split(":")[0])
                    .containsExactly("carry_in not equal to previous carry_out", "organizers not balanced", "payout sum");
        }
    }

    private ResultActions call(String action, LocalDate date) throws Exception {
        return mvc.perform(post("/api/admin/settlements/" + action).param("date", date.toString()));
    }

    private static int confirmed(CompletableFuture<Integer> future) throws ExecutionException, InterruptedException, TimeoutException {
        return future.get(30, TimeUnit.SECONDS);
    }

    private TransactionTemplate readCommitted() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /** 지급액만 정해 확정 전 정산 한 행을 넣는다 */
    private void calculated(LocalDate date, long organizerId, long payout) {
        jdbc.update("""
                INSERT INTO settlement (settle_date, organizer_id, total_sales, total_refunds, platform_fee, pg_fee,
                                        payout_amount, status)
                VALUES (?, ?, ?, ?, 0, 0, ?, 'CALCULATED')""",
                date, organizerId, Math.max(payout, 0), Math.max(-payout, 0), payout);
    }

    /** "carry_in -> final_payout, carry_out 상태". 확정 전이면 상태만 */
    private String carry(LocalDate date, long organizerId) {
        return jdbc.queryForObject("""
                SELECT CONCAT(IF(status = 'CALCULATED', '', CONCAT(carry_in, ' -> ', final_payout, ', ', carry_out, ' ')), status)
                  FROM settlement WHERE settle_date = ? AND organizer_id = ?""", String.class, date, organizerId);
    }
}
