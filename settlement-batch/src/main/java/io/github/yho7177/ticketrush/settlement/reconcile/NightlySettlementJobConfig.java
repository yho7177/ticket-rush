package io.github.yho7177.ticketrush.settlement.reconcile;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameter;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.partition.Partitioner;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
import org.springframework.batch.infrastructure.item.database.builder.JdbcCursorItemReaderBuilder;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 야간 정산 작업의 앞부분: PG 파일 적재 → 양방향 대사 → 판정(6단계). 정산 계산은 7단계에서 settlementStep을 채운다.
 * <pre>
 * JobParameter: targetDate=2026-11-30 (이것 하나. 같은 날짜 = 같은 JobInstance)
 *
 * pgFileLoadStep ─▶ pgSideReconcileStep(파티션 N개) ─▶ ourSideReconcileStep ─▶ 판정 Decider
 *                                                                              ├─ CONTINUE ─▶ settlementStep
 *                                                                              └─ HALT(불일치 > 1%) ─▶ Job FAILED
 * </pre>
 * 세 Step은 모두 다시 실행해도 결과가 같다(멱등). 적재는 {@code ON DUPLICATE KEY UPDATE}, 대사 결과는
 * UNIQUE(settle_date, pg_tx_id) upsert라서, 멈춘 Job을 재시작하면 처음부터 다시 해도 건수가 늘지 않는다.
 * 그래서 세 Step 모두 {@code allowStartIfComplete(true)}로 두고, Reader는 재시작 위치를 저장하지 않는다(saveState=false):
 * 재시작은 보통 PG가 파일을 다시 보낸 뒤라, 이전 파일 기준 위치에서 이어 읽으면 안 된다(ADR 0024).
 */
@Configuration
public class NightlySettlementJobConfig {

    public static final String JOB_NAME = "nightlySettlementJob";
    public static final String TARGET_DATE = "targetDate";

    private static final Logger log = LoggerFactory.getLogger(NightlySettlementJobConfig.class);

    private final JobRepository jobRepository;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final ReconciliationProperties properties;

    public NightlySettlementJobConfig(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                                      DataSource dataSource, ReconciliationProperties properties) {
        this.jobRepository = jobRepository;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.properties = properties;
    }

    @Bean
    Job nightlySettlementJob(Step pgFileLoadStep, Step pgSideReconcileStep, Step ourSideReconcileStep,
                             ReconciliationDecider reconciliationDecider) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .validator(NightlySettlementJobConfig::validate)
                .start(pgFileLoadStep)
                .next(pgSideReconcileStep)
                .next(ourSideReconcileStep)
                .next(reconciliationDecider)
                    .on(ReconciliationDecider.HALT.getName()).fail()
                .from(reconciliationDecider)
                    .on("*").to(settlementStep())
                .end()
                .build();
    }

    @Bean
    ReconciliationDecider reconciliationDecider(ReconciliationRepository results, ReconciliationMetrics metrics) {
        return new ReconciliationDecider(results, metrics, jobRepository, properties.mismatchThreshold());
    }

    /** JobParameter는 targetDate 하나. 다른 값을 섞으면 같은 날짜가 다른 JobInstance가 되므로 막는다 */
    static void validate(JobParameters parameters) throws InvalidJobParametersException {
        Set<String> names = parameters.parameters().stream().map(JobParameter::name).collect(Collectors.toSet());
        if (!names.equals(Set.of(TARGET_DATE))) {
            throw new InvalidJobParametersException("JobParameter는 targetDate 하나만 받습니다: " + names);
        }
        try {
            targetDate(parameters);
        } catch (DateTimeParseException e) {
            throw new InvalidJobParametersException("targetDate는 yyyy-MM-dd 형식이어야 합니다: " + parameters);
        }
    }

    static LocalDate targetDate(JobParameters parameters) {
        return LocalDate.parse(parameters.getString(TARGET_DATE));
    }

    // ---------------------------------------------------------------- 1. pgFileLoadStep

    @Bean
    Step pgFileLoadStep(FlatFileItemReader<PgFileLine> pgFileReader, ItemProcessor<PgFileLine, PgFileLine> pgFileLineCheck,
                        JdbcBatchItemWriter<PgFileLine> pgTransactionWriter) {
        return new StepBuilder("pgFileLoadStep", jobRepository)
                .<PgFileLine, PgFileLine>chunk(properties.chunkSize())
                .reader(pgFileReader)
                .processor(pgFileLineCheck)
                .writer(pgTransactionWriter)
                .transactionManager(transactionManager)
                .allowStartIfComplete(true)
                .build();
    }

    @Bean
    @StepScope
    FlatFileItemReader<PgFileLine> pgFileReader(@Value("#{jobParameters['targetDate']}") String targetDate) {
        var file = properties.pgFile(LocalDate.parse(targetDate));
        return new FlatFileItemReaderBuilder<PgFileLine>()
                .name("pgFileReader")
                // 파일이 없으면 Step을 연 순간 실패한다(빈 날짜로 넘어가 전부 MISSING_IN_PG가 되지 않게)
                .resource(new FileSystemResource(file))
                .strict(true)
                .encoding("UTF-8")
                .linesToSkip(1)
                .skippedLinesCallback(header -> {
                    if (!PgFileLine.HEADER.equals(header)) {
                        throw new FlatFileParseException("PG 파일 헤더가 다릅니다: " + file, header);
                    }
                })
                .delimited()
                .names(PgFileLine.COLUMNS)
                .fieldSetMapper(PgFileLine::of)
                // 재시작하면 처음부터 다시 읽는다. 중복은 ON DUPLICATE KEY UPDATE가 흡수한다
                .saveState(false)
                .build();
    }

    /** 파일 날짜와 거래 날짜가 다르면 파일이 잘못 온 것이다. 그대로 적재하지 않고 Step을 실패시킨다 */
    @Bean
    @StepScope
    ItemProcessor<PgFileLine, PgFileLine> pgFileLineCheck(@Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return line -> {
            if (!line.txAt().toLocalDate().equals(date)) {
                throw new IllegalStateException("PG 파일(%s)에 다른 날짜 거래가 있습니다: %s %s"
                        .formatted(date, line.pgTxId(), line.txAt()));
            }
            return line;
        };
    }

    /**
     * 같은 줄을 다시 적재하면 덮어쓴다(UNIQUE(settle_date, pg_tx_id, tx_type)).
     * rewriteBatchedStatements=true가 청크 하나를 다중 행 INSERT 한 문장으로 보낸다.
     */
    @Bean
    @StepScope
    JdbcBatchItemWriter<PgFileLine> pgTransactionWriter(@Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return new JdbcBatchItemWriterBuilder<PgFileLine>()
                .dataSource(dataSource)
                .sql("""
                        INSERT INTO pg_transaction (settle_date, pg_tx_id, order_id, tx_type, cancel_tx_id, amount, pg_fee, tx_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) AS n
                        ON DUPLICATE KEY UPDATE order_id = n.order_id, cancel_tx_id = n.cancel_tx_id,
                                                amount = n.amount, pg_fee = n.pg_fee, tx_at = n.tx_at""")
                .itemPreparedStatementSetter((line, ps) -> {
                    ps.setObject(1, date);
                    ps.setString(2, line.pgTxId());
                    ps.setLong(3, line.orderId());
                    ps.setString(4, line.txType().name());
                    ps.setString(5, line.cancelTxId());
                    ps.setLong(6, line.amount());
                    ps.setLong(7, line.pgFee());
                    ps.setObject(8, line.txAt());
                })
                // 다중 행으로 합친 문장은 행별 결과 대신 SUCCESS_NO_INFO를 돌려주고, 덮어쓴 행은 2로 센다
                .assertUpdates(false)
                .build();
    }

    // ---------------------------------------------------------------- 2. pgSideReconcileStep (파티션)

    /** PG 승인 줄을 거래 번호 구간 N개로 나눠 동시에 대사한다 */
    @Bean
    Step pgSideReconcileStep(Step pgSideReconcileWorker, Partitioner pgSidePartitioner) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("reconcile-");
        executor.setVirtualThreads(true);
        executor.setConcurrencyLimit(properties.gridSize());
        return new StepBuilder("pgSideReconcileStep", jobRepository)
                .partitioner("pgSideReconcileWorker", pgSidePartitioner)
                .step(pgSideReconcileWorker)
                .gridSize(properties.gridSize())
                .taskExecutor(executor)
                .allowStartIfComplete(true)
                .build();
    }

    /**
     * PG 승인 줄을 거래 번호(pg_tx_id) 순으로 gridSize등분한다. 파티션 i는 [from, to) 구간을 맡는다(첫 구간은 from 없음,
     * 마지막 구간은 to 없음). 결과 테이블의 PK가 (settle_date, pg_tx_id)라서 파티션마다 PK의 서로 다른 구간에 순서대로 쓴다.
     * id 구간으로 나누면 파일 순서(승인 시각 순)라 네 파티션이 PK 전체에 흩어져 쓴다.
     * <p>
     * 파티션 이름에 JobExecution id를 붙인다. 이름이 같으면 재시작 때 Spring Batch가 지난 실행의 파티션 컨텍스트
     * (지난 파일 기준 구간)를 그대로 다시 써서, 다시 적재한 파일의 구간과 어긋난다.
     */
    @Bean
    @StepScope
    Partitioner pgSidePartitioner(@Value("#{jobParameters['targetDate']}") String targetDate,
                                  @Value("#{stepExecution.jobExecutionId}") long jobExecutionId) {
        LocalDate date = LocalDate.parse(targetDate);
        return gridSize -> {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pg_transaction WHERE settle_date = ? AND tx_type = 'APPROVE'", Long.class, date);
            // 경계 = i × count / gridSize 번째 거래 번호. UNIQUE(settle_date, pg_tx_id, tx_type) 인덱스만 훑는다
            String[] bounds = new String[gridSize + 1];
            for (int i = 1; i < gridSize; i++) {
                List<String> found = jdbc.queryForList("""
                        SELECT pg_tx_id FROM pg_transaction WHERE settle_date = ? AND tx_type = 'APPROVE'
                         ORDER BY pg_tx_id LIMIT 1 OFFSET ?""", String.class, date, i * count / gridSize);
                bounds[i] = found.isEmpty() ? null : found.getFirst();
            }
            Map<String, ExecutionContext> partitions = new HashMap<>();
            for (int i = 0; i < gridSize; i++) {
                ExecutionContext context = new ExecutionContext();
                if (bounds[i] != null) {
                    context.putString("fromPgTxId", bounds[i]);
                }
                if (bounds[i + 1] != null) {
                    context.putString("toPgTxId", bounds[i + 1]);
                }
                partitions.put("e%d-p%d".formatted(jobExecutionId, i), context);
            }
            log.info("pgSideReconcileStep 파티션 {}개, PG 승인 줄 {}건, 경계 {}", gridSize, count,
                    java.util.Arrays.toString(bounds));
            return partitions;
        };
    }

    @Bean
    Step pgSideReconcileWorker(JdbcCursorItemReader<Reconciler.PgSideRow> pgSideReader,
                               ItemProcessor<Reconciler.PgSideRow, ReconciliationResult> pgSideProcessor,
                               JdbcBatchItemWriter<ReconciliationResult> reconciliationResultWriter) {
        return new StepBuilder("pgSideReconcileWorker", jobRepository)
                .<Reconciler.PgSideRow, ReconciliationResult>chunk(properties.chunkSize())
                .reader(pgSideReader)
                .processor(pgSideProcessor)
                .writer(reconciliationResultWriter)
                .transactionManager(transactionManager)
                .allowStartIfComplete(true)
                .build();
    }

    /**
     * PG 승인 줄 기준 LEFT JOIN: 같은 날 취소 줄이 있는지, 같은 거래 번호의 우리 결제가 있는지.
     * 우리 결제는 승인 날짜와 상관없이 거래 번호로 찾는다(우리 결제가 아예 없을 때만 MISSING_IN_OURS).
     */
    @Bean
    @StepScope
    JdbcCursorItemReader<Reconciler.PgSideRow> pgSideReader(
            @Value("#{jobParameters['targetDate']}") String targetDate,
            @Value("#{stepExecutionContext['fromPgTxId']}") String from,
            @Value("#{stepExecutionContext['toPgTxId']}") String to) {
        LocalDate date = LocalDate.parse(targetDate);
        List<Object> args = new ArrayList<>(List.of(date));
        String range = "";
        if (from != null) {
            range += " AND a.pg_tx_id >= ?";
            args.add(from);
        }
        if (to != null) {
            range += " AND a.pg_tx_id < ?";
            args.add(to);
        }
        return new JdbcCursorItemReaderBuilder<Reconciler.PgSideRow>()
                .name("pgSideReader")
                .dataSource(dataSource)
                .sql("""
                        SELECT a.pg_tx_id, a.order_id, a.amount, c.id IS NOT NULL AS pg_cancelled,
                               p.id, p.amount, p.status, p.cancelled_at
                          FROM pg_transaction a
                          LEFT JOIN pg_transaction c
                                 ON c.settle_date = a.settle_date AND c.pg_tx_id = a.pg_tx_id AND c.tx_type = 'CANCEL'
                          LEFT JOIN payment p ON p.pg_tx_id = a.pg_tx_id
                         WHERE a.settle_date = ? AND a.tx_type = 'APPROVE'%s
                         ORDER BY a.pg_tx_id
                        """.formatted(range))
                .queryArguments(args.toArray())
                // MySQL 드라이버는 fetchSize가 Integer.MIN_VALUE일 때만 행을 스트리밍한다
                .fetchSize(Integer.MIN_VALUE)
                .verifyCursorPosition(false)
                .saveState(false)
                .rowMapper((rs, i) -> new Reconciler.PgSideRow(rs.getString(1), rs.getLong(2), rs.getLong(3),
                        rs.getBoolean(4), rs.getObject(5, Long.class), rs.getObject(6, Long.class), rs.getString(7),
                        rs.getObject(8, LocalDateTime.class)))
                .build();
    }

    @Bean
    @StepScope
    ItemProcessor<Reconciler.PgSideRow, ReconciliationResult> pgSideProcessor(
            @Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return row -> Reconciler.pgSide(row, date);
    }

    // ---------------------------------------------------------------- 3. ourSideReconcileStep

    @Bean
    Step ourSideReconcileStep(JdbcCursorItemReader<Reconciler.OurSideRow> ourSideReader,
                              ItemProcessor<Reconciler.OurSideRow, ReconciliationResult> ourSideProcessor,
                              JdbcBatchItemWriter<ReconciliationResult> reconciliationResultWriter) {
        return new StepBuilder("ourSideReconcileStep", jobRepository)
                .<Reconciler.OurSideRow, ReconciliationResult>chunk(properties.chunkSize())
                .reader(ourSideReader)
                .processor(ourSideProcessor)
                .writer(reconciliationResultWriter)
                .transactionManager(transactionManager)
                .allowStartIfComplete(true)
                .build();
    }

    /** D일에 승인된 우리 결제 중 D일 PG 파일에 승인 줄이 없는 것만 읽는다(반조인은 DB가 한다) */
    @Bean
    @StepScope
    JdbcCursorItemReader<Reconciler.OurSideRow> ourSideReader(@Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return new JdbcCursorItemReaderBuilder<Reconciler.OurSideRow>()
                .name("ourSideReader")
                .dataSource(dataSource)
                .sql("""
                        SELECT p.id, p.pg_tx_id, p.amount, p.status, p.cancelled_at
                          FROM payment p
                         WHERE p.approved_at >= ? AND p.approved_at < ?
                           AND NOT EXISTS (SELECT 1 FROM pg_transaction a
                                            WHERE a.settle_date = ? AND a.pg_tx_id = p.pg_tx_id AND a.tx_type = 'APPROVE')
                        """)
                .queryArguments(date.atStartOfDay(), date.plusDays(1).atStartOfDay(), date)
                .fetchSize(Integer.MIN_VALUE)
                .verifyCursorPosition(false)
                .saveState(false)
                .rowMapper(NightlySettlementJobConfig::ourSideRow)
                .build();
    }

    private static Reconciler.OurSideRow ourSideRow(ResultSet rs, int i) throws SQLException {
        return new Reconciler.OurSideRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                rs.getObject(5, LocalDateTime.class));
    }

    @Bean
    @StepScope
    ItemProcessor<Reconciler.OurSideRow, ReconciliationResult> ourSideProcessor(
            @Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return row -> Reconciler.ourSide(row, date);
    }

    /** 거래당 결과 한 행. 다시 대사하면 유형·금액·상태를 덮어쓴다(V6, UNIQUE(settle_date, pg_tx_id)) */
    @Bean
    JdbcBatchItemWriter<ReconciliationResult> reconciliationResultWriter() {
        return new JdbcBatchItemWriterBuilder<ReconciliationResult>()
                .dataSource(dataSource)
                .sql("""
                        INSERT INTO reconciliation_result (settle_date, pg_tx_id, payment_id, result_type, our_amount,
                                                           pg_amount, our_status, pg_status, detail, reconciled_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) AS n
                        ON DUPLICATE KEY UPDATE payment_id = n.payment_id, result_type = n.result_type,
                                                our_amount = n.our_amount, pg_amount = n.pg_amount,
                                                our_status = n.our_status, pg_status = n.pg_status,
                                                detail = n.detail, reconciled_at = n.reconciled_at""")
                .itemPreparedStatementSetter((r, ps) -> {
                    ps.setObject(1, r.settleDate());
                    ps.setString(2, r.pgTxId());
                    ps.setObject(3, r.paymentId());
                    ps.setString(4, r.type().name());
                    ps.setObject(5, r.ourAmount());
                    ps.setObject(6, r.pgAmount());
                    ps.setString(7, r.ourStatus());
                    ps.setString(8, r.pgStatus());
                    ps.setString(9, r.detail());
                    ps.setObject(10, LocalDateTime.now());
                })
                .assertUpdates(false)
                .build();
    }

    // ---------------------------------------------------------------- 4. settlementStep (7단계)

    /** 판정을 통과한 날짜만 여기 온다. 정산 계산(기획사 일 정산)은 7단계에서 이 Step을 바꾼다 */
    private Step settlementStep() {
        return new StepBuilder("settlementStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    LocalDate date = targetDate(chunkContext.getStepContext().getStepExecution().getJobParameters());
                    Long matched = new JdbcTemplate(dataSource).queryForObject("""
                            SELECT COUNT(*) FROM reconciliation_result WHERE settle_date = ? AND result_type = ?""",
                            Long.class, date, ReconciliationResultType.MATCHED.name());
                    log.info("정산 대상(MATCHED) {}건, targetDate={}. 정산 계산은 7단계에서 구현", matched, date);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }
}
