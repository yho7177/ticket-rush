package io.github.yho7177.ticketrush.settlement.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import io.github.yho7177.ticketrush.settlement.admin.SettlementJobService;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/**
 * 정산이 잘못될 때: 데이터 오류 skip, 일시 오류 재시도, 도중에 죽은 뒤 재시작, 죽은 실행의 복구. 데이터는 {@link SettlementTestBase}.
 */
@EnabledIfDockerAvailable
class SettlementFaultTest extends SettlementTestBase {

    @Autowired
    SettlementJobService service;

    @Test
    void 데이터_오류_거래만_건너뛰고_기록한다() throws Exception {
        writePgFile(Set.of(50L));   // PG 수수료가 결제금액보다 크다

        run();

        assertThat(skips()).containsExactly("saleDetailWorker " + txId(50) + " PROCESS SettlementDataException");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id = 50", Long.class)).isZero();
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 1 + SAME_DAY_REFUNDS);
    }

    @Test
    void 쓰기에서_데이터_오류가_나면_같은_청크의_나머지는_저장된다() throws Exception {
        doAnswer(call -> {
            Chunk<SettlementLine> chunk = call.getArgument(0);
            if (chunk.getItems().stream().anyMatch(line -> line.paymentId() == 77)) {
                throw new DataIntegrityViolationException("일부러 낸 제약 위반");
            }
            return call.callRealMethod();
        }).when(settlementLineWriter).write(any());

        run();

        assertThat(skips()).containsExactly("saleDetailWorker " + txId(77) + " WRITE DataIntegrityViolationException");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_detail WHERE payment_id = 77", Long.class)).isZero();
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 1 + SAME_DAY_REFUNDS);
    }

    @Test
    void skip은_파티션을_합쳐_100건까지_되고_101건이면_Job이_실패한다() throws Exception {
        writePgFile(LongStream.rangeClosed(101, 200).boxed().collect(Collectors.toSet()));
        run();
        assertThat(skips()).hasSize(100);
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 100 + SAME_DAY_REFUNDS);

        clear();
        writePgFile(LongStream.rangeClosed(101, 201).boxed().collect(Collectors.toSet()));
        run(D, BatchStatus.FAILED);
        assertThat(skips()).hasSize(100);

        // 재시작해도 이미 기록된 거래를 새로 세지 않고, 101번째에서 다시 실패한다
        run(D, BatchStatus.FAILED);
        assertThat(skips()).hasSize(100);
    }

    @Test
    void 일시_오류는_3번까지_다시_하고_결과가_같다() throws Exception {
        run();
        Map<String, Object> expected = fingerprint();

        clear();
        AtomicInteger failures = deadlocksInP2(3);
        run();
        assertThat(failures).hasValue(3);
        assertThat(fingerprint()).isEqualTo(expected);
        assertThat(skips()).isEmpty();

        clear();
        deadlocksInP2(4);
        Collection<StepExecution> failed = run(D, BatchStatus.FAILED);
        assertThat(failed).filteredOn(s -> s.getStepName().equals("saleDetailWorker:p2"))
                .allSatisfy(s -> assertThat(s.getStatus()).isEqualTo(BatchStatus.FAILED));
        assertThat(skips()).isEmpty();
    }

    @Test
    void p3가_3번째_청크_뒤에_죽으면_재시작은_p3만_4번째_청크부터_이어_하고_결과가_같다() throws Exception {
        run();
        Map<String, Object> uninterrupted = fingerprint();
        List<String> p3 = jdbc.queryForList("""
                SELECT pg_tx_id FROM reconciliation_result WHERE settle_date = ? AND result_type = 'MATCHED'
                 ORDER BY pg_tx_id LIMIT 38 OFFSET 111""", String.class, D);
        jobRepositoryTestUtils.removeJobExecutions();
        jdbc.execute("TRUNCATE TABLE settlement_detail");

        // 4번째 청크의 INSERT까지 끝난 뒤 커밋 전에 죽는다
        AtomicInteger p3Chunks = new AtomicInteger();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (partition().equals("p3") && p3Chunks.incrementAndGet() == 4) {
                throw new IllegalStateException("p3 강제 종료");
            }
            return result;
        }).when(settlementLineWriter).write(any());

        Collection<StepExecution> failed = run(D, BatchStatus.FAILED);

        assertThat(failed).filteredOn(s -> s.getStepName().startsWith("saleDetailWorker:"))
                .hasSize(8)
                .allSatisfy(s -> assertThat(s.getStatus()).as(s.getStepName()).isEqualTo(
                        s.getStepName().endsWith(":p3") ? BatchStatus.FAILED : BatchStatus.COMPLETED));
        // p3는 3청크(21건)만 커밋됐고, 4번째 청크의 7건은 롤백됐다
        assertThat(savedIn(p3)).containsExactlyElementsOf(p3.subList(0, 21));
        assertThat(fingerprint().get("line_count")).isEqualTo(MATCHED - 17);

        // 재시작: 어느 파티션이 어떤 거래를 썼는지 모두 기록한다
        Map<String, List<String>> written = new ConcurrentHashMap<>();
        doAnswer(call -> {
            Chunk<SettlementLine> chunk = call.getArgument(0);
            chunk.forEach(line -> written.computeIfAbsent(partition(), k -> new CopyOnWriteArrayList<>()).add(line.pgTxId()));
            return call.callRealMethod();
        }).when(settlementLineWriter).write(any());

        Collection<StepExecution> restarted = run();

        assertThat(workers(restarted)).isEqualTo(Map.of("p3", 17L));
        // saleDetailStep이 실패해 못 돌았던 환불 Step도 이번에 돈다
        assertThat(written).isEqualTo(Map.of("p3", p3.subList(21, 38),
                "refundDetailStep", LongStream.rangeClosed(1, 10).mapToObj(SettlementStepsTest::txId).toList()));
        // 대사 Step은 정산과 달리 처음부터 다시 돌았다
        assertThat(restarted).extracting(StepExecution::getStepName).contains("pgFileLoadStep", "ourSideReconcileStep");
        assertThat(fingerprint()).isEqualTo(uninterrupted);
    }

    @Test
    void 강제_종료로_실행_중에_묶인_날짜는_복구한_뒤_이어_한다() throws Exception {
        run();
        Map<String, Object> uninterrupted = fingerprint();
        clear();
        AtomicInteger p3Chunks = new AtomicInteger();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (partition().equals("p3") && p3Chunks.incrementAndGet() == 4) {
                throw new IllegalStateException("p3 강제 종료");
            }
            return result;
        }).when(settlementLineWriter).write(any());
        run(D, BatchStatus.FAILED);
        // 프로세스가 죽으면 끝났다는 기록을 남기지 못한다
        for (String table : List.of("BATCH_JOB_EXECUTION", "BATCH_STEP_EXECUTION")) {
            jdbc.update("UPDATE " + table + " SET status = 'STARTED', exit_code = 'UNKNOWN', end_time = NULL WHERE status = 'FAILED'");
        }

        mvc.perform(post("/api/admin/settlement-jobs").param("date", D.toString())).andExpect(status().isConflict());
        // 방금까지 갱신됐으면 다른 프로세스에서 살아 있을 수 있어 거절한다
        mvc.perform(post("/api/admin/settlement-jobs/recover").param("date", D.toString())).andExpect(status().isConflict());

        for (String table : List.of("BATCH_JOB_EXECUTION", "BATCH_STEP_EXECUTION")) {
            jdbc.update("UPDATE " + table + " SET last_updated = last_updated - INTERVAL 6 MINUTE");
        }
        mvc.perform(post("/api/admin/settlement-jobs/recover").param("date", D.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"));
        mvc.perform(post("/api/admin/settlement-jobs").param("date", D.toString()))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.restart").value(true));
        awaitCompleted(D);

        // 재시작한 실행에서 p3만 남은 17건을 썼다
        assertThat(jdbc.queryForList("""
                SELECT CONCAT(step_name, ' ', write_count) FROM BATCH_STEP_EXECUTION
                 WHERE job_execution_id = ? AND step_name LIKE 'saleDetailWorker:%'""", String.class, service.lastExecution(D).id()))
                .containsExactly("saleDetailWorker:p3 17");
        assertThat(fingerprint()).isEqualTo(uninterrupted);
    }

    @Test
    void 복구할_실행이_없거나_끝났으면_거절한다() throws Exception {
        mvc.perform(post("/api/admin/settlement-jobs/recover").param("date", D.toString())).andExpect(status().isNotFound());
        run();
        mvc.perform(post("/api/admin/settlement-jobs/recover").param("date", D.toString())).andExpect(status().isConflict());
    }

    @Test
    void 여러_날짜를_한꺼번에_요청해도_한_번에_하나씩_순서대로_돈다() {
        service.launch(D);
        service.launch(NEXT);
        // 아직 차례가 오지 않은 날짜도 다시 받지 않는다
        assertThatThrownBy(() -> service.launch(NEXT)).hasMessageContaining("실행 중");
        assertThatThrownBy(() -> service.recover(D)).hasMessageContaining("살아 있");
        awaitCompleted(D);
        awaitCompleted(NEXT);

        assertThat(service.lastExecution(NEXT).startTime()).isAfterOrEqualTo(service.lastExecution(D).endTime());
        // 앞 날짜가 끝난 뒤 돌아서 전날 판매의 환불이 빠지지 않았다
        assertThat(refundedPayments(NEXT)).containsExactly(11L, 12L, 13L);
    }

    void awaitCompleted(LocalDate date) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(service.lastExecution(date)).isNotNull();
            assertThat(service.lastExecution(date).status()).isEqualTo("COMPLETED");
        });
    }
}
