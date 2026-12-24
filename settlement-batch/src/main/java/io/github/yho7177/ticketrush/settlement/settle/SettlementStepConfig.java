package io.github.yho7177.ticketrush.settlement.settle;

import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import io.github.yho7177.ticketrush.settlement.reconcile.PgTxIdRangePartitioner;
import io.github.yho7177.ticketrush.settlement.reconcile.StepThroughput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.partition.Partitioner;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.database.AbstractPagingItemReader;
import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader;
import org.springframework.batch.infrastructure.item.database.Order;
import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.batch.infrastructure.item.database.support.MySqlPagingQueryProvider;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * nightlySettlementJob의 정산 Step(7단계). 대사 판정을 통과한 날짜만 온다.
 * <p>
 * 대사 Step과 달리 재시작하면 커밋된 청크 다음부터 이어 한다: Reader가 읽은 위치를 저장하고,
 * 끝난 Step은 다시 돌지 않는다(ADR 0029).
 */
@Configuration
public class SettlementStepConfig {

    private static final Logger log = LoggerFactory.getLogger(SettlementStepConfig.class);

    /** 데드락·락 대기 시간 초과만 3번 다시 한다(200ms, 400ms, 800ms 뒤) */
    private static final RetryPolicy TRANSIENT_ERRORS = RetryPolicy.builder()
            .includes(TransientDataAccessException.class)
            .maxRetries(3).delay(Duration.ofMillis(200)).multiplier(2)
            .build();

    static final String SALE_COLUMNS = """
            STRAIGHT_JOIN r.pg_tx_id, r.payment_id, e.organizer_id, p.amount, o.platform_fee_rate, t.pg_fee""";
    static final String SALE_TABLES = """
            reconciliation_result r
            JOIN pg_transaction t
              ON t.settle_date = r.settle_date AND t.pg_tx_id = r.pg_tx_id AND t.tx_type = 'APPROVE'
            JOIN payment p ON p.id = r.payment_id
            JOIN reservation v ON v.id = p.reservation_id
            JOIN event e ON e.id = v.event_id
            JOIN organizer o ON o.id = e.organizer_id""";
    static final RowMapper<SaleRow> SALE_ROW = (rs, i) -> new SaleRow(rs.getString(1), rs.getLong(2), rs.getLong(3),
            rs.getLong(4), rs.getBigDecimal(5), rs.getLong(6));

    private final JobRepository jobRepository;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final SettlementProperties properties;

    public SettlementStepConfig(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                                DataSource dataSource, SettlementProperties properties) {
        this.jobRepository = jobRepository;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.properties = properties;
    }

    // ---------------------------------------------------------------- saleDetailStep

    /**
     * 대사 결과가 MATCHED인 거래마다 SALE 줄 하나. 거래 번호 구간 N개를 동시에 처리한다.
     * 재시작하면 끝난 파티션은 건너뛰고, 실패한 파티션만 저장된 구간과 위치에서 이어 간다.
     */
    @Bean
    @ConditionalOnExpression("'${settlement.experiment:}' != 'multi-threaded'")
    Step saleDetailStep(Step saleDetailWorker, Partitioner salePartitioner) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("settle-");
        executor.setVirtualThreads(true);
        executor.setConcurrencyLimit(properties.gridSize());
        return new StepBuilder("saleDetailStep", jobRepository)
                .partitioner("saleDetailWorker", salePartitioner)
                .step(saleDetailWorker)
                .gridSize(properties.gridSize())
                .taskExecutor(executor)
                .build();
    }

    /** 이름을 p0~p7로 고정한다. 실행마다 바꾸면 재시작 때 이어 할 수 없다(ADR 0029) */
    @Bean
    @StepScope
    Partitioner salePartitioner(@Value("#{jobParameters['targetDate']}") String targetDate) {
        return new PgTxIdRangePartitioner(new JdbcTemplate(dataSource),
                "reconciliation_result WHERE settle_date = ? AND result_type = 'MATCHED'", LocalDate.parse(targetDate), "");
    }

    @Bean
    Step saleDetailWorker(AbstractPagingItemReader<SaleRow> saleReader, ItemProcessor<SaleRow, SettlementLine> saleProcessor,
                          JdbcBatchItemWriter<SettlementLine> settlementLineWriter, SettlementSkips settlementSkips,
                          StepThroughput throughput) {
        return new StepBuilder("saleDetailWorker", jobRepository)
                .<SaleRow, SettlementLine>chunk(properties.chunkSize())
                .reader(saleReader)
                .processor(saleProcessor)
                .writer(settlementLineWriter)
                .transactionManager(transactionManager)
                .faultTolerant()
                .retryPolicy(TRANSIENT_ERRORS)
                .skipPolicy(settlementSkips)
                .skipListener(settlementSkips)
                .listener(throughput.of("saleDetailStep"))
                .build();
    }

    /**
     * 거래 번호 키셋 페이지: 다음 페이지는 {@code pg_tx_id > 마지막으로 읽은 값}부터 읽는다.
     * STRAIGHT_JOIN은 reconciliation_result부터 읽게 고정한다. 작은 organizer부터 읽는 계획이 되면
     * 페이지마다 그날 거래 전체를 정렬한다.
     */
    @Bean
    @StepScope
    @ConditionalOnExpression("'${settlement.experiment:}' != 'offset'")
    JdbcPagingItemReader<SaleRow> saleReader(
            @Value("#{jobParameters['targetDate']}") String targetDate,
            @Value("#{stepExecutionContext['fromPgTxId']}") String from,
            @Value("#{stepExecutionContext['toPgTxId']}") String to) throws Exception {
        MySqlPagingQueryProvider query = new MySqlPagingQueryProvider();
        query.setSelectClause(SALE_COLUMNS);
        query.setFromClause(SALE_TABLES);
        String where = "r.settle_date = :date AND r.result_type = 'MATCHED'";
        Map<String, Object> parameters = new HashMap<>(Map.of("date", LocalDate.parse(targetDate)));
        if (from != null) {
            where += " AND r.pg_tx_id >= :from";
            parameters.put("from", from);
        }
        if (to != null) {
            where += " AND r.pg_tx_id < :to";
            parameters.put("to", to);
        }
        query.setWhereClause(where);
        query.setSortKeys(Map.of("r.pg_tx_id", Order.ASCENDING));
        return new JdbcPagingItemReaderBuilder<SaleRow>()
                .name("saleReader")
                .dataSource(dataSource)
                .queryProvider(query)
                .parameterValues(parameters)
                .pageSize(properties.chunkSize())
                .rowMapper(SALE_ROW)
                .build();
    }

    @Bean
    @StepScope
    ItemProcessor<SaleRow, SettlementLine> saleProcessor(@Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return row -> SettlementLine.sale(row, date);
    }

    // ---------------------------------------------------------------- refundDetailStep

    /**
     * D일에 환불된 결제마다 REFUND 줄 하나. 판매한 날의 SALE 줄은 읽기만 한다.
     * 하루 환불은 판매의 몇 %라 파티션으로 나누지 않는다.
     */
    @Bean
    Step refundDetailStep(JdbcPagingItemReader<RefundRow> refundReader,
                          ItemProcessor<RefundRow, SettlementLine> refundProcessor,
                          JdbcBatchItemWriter<SettlementLine> settlementLineWriter, SettlementSkips settlementSkips,
                          StepThroughput throughput) {
        return new StepBuilder("refundDetailStep", jobRepository)
                .<RefundRow, SettlementLine>chunk(properties.chunkSize())
                .reader(refundReader)
                .processor(refundProcessor)
                .writer(settlementLineWriter)
                .transactionManager(transactionManager)
                .faultTolerant()
                .retryPolicy(TRANSIENT_ERRORS)
                .skipPolicy(settlementSkips)
                .skipListener(settlementSkips)
                .listener(throughput.of("refundDetailStep"))
                .build();
    }

    /**
     * D일 PG 파일의 취소 줄 중 우리도 취소했고 SALE 줄이 있는 것만 읽는다(ADR 0027). 우리가 취소했다는 근거는
     * 취소 번호가 같은 refund 기록이거나, refund 없이 CANCELLED인 결제(만료와 승인이 겹쳐 자동 취소)다.
     * 한쪽만 있는 환불은 여기서 빠진다.
     */
    @Bean
    @StepScope
    JdbcPagingItemReader<RefundRow> refundReader(@Value("#{jobParameters['targetDate']}") String targetDate) throws Exception {
        MySqlPagingQueryProvider query = new MySqlPagingQueryProvider();
        query.setSelectClause("""
                STRAIGHT_JOIN t.pg_tx_id, s.payment_id, s.organizer_id, COALESCE(r.amount, p.amount), t.amount,
                s.gross_amount, s.platform_fee, s.pg_fee, s.net_amount""");
        query.setFromClause("""
                pg_transaction t
                JOIN settlement_detail s ON s.pg_tx_id = t.pg_tx_id AND s.line_type = 'SALE'
                JOIN payment p ON p.id = s.payment_id
                LEFT JOIN refund r ON r.payment_id = p.id""");
        query.setWhereClause("""
                t.settle_date = :date AND t.tx_type = 'CANCEL'
                AND (r.pg_refund_tx_id = t.cancel_tx_id OR (r.id IS NULL AND p.status = 'CANCELLED'))""");
        query.setSortKeys(Map.of("t.pg_tx_id", Order.ASCENDING));
        return new JdbcPagingItemReaderBuilder<RefundRow>()
                .name("refundReader")
                .dataSource(dataSource)
                .queryProvider(query)
                .parameterValues(Map.of("date", LocalDate.parse(targetDate)))
                .pageSize(properties.chunkSize())
                .rowMapper((rs, i) -> new RefundRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9)))
                .build();
    }

    @Bean
    @StepScope
    ItemProcessor<RefundRow, SettlementLine> refundProcessor(@Value("#{jobParameters['targetDate']}") String targetDate) {
        LocalDate date = LocalDate.parse(targetDate);
        return row -> SettlementLine.refund(row, date);
    }

    // ---------------------------------------------------------------- summaryStep

    /** 기획사별 합계. 확정·지급된 정산은 다시 돌려도 바뀌지 않는다 */
    @Bean
    Step summaryStep(SettlementRepository settlements) {
        return new StepBuilder("summaryStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    LocalDate date = LocalDate.parse(contribution.getStepExecution().getJobParameters().getString("targetDate"));
                    settlements.summarize(date);
                    SettlementRepository.Totals totals = settlements.totals(date);
                    contribution.incrementWriteCount(totals.organizers() - totals.locked());
                    log.info("[정산 합계] targetDate={} 기획사 {}곳(확정·지급되어 그대로 둔 {}곳), 지급액 합계 {}원",
                            date, totals.organizers(), totals.locked(), totals.payoutAmount());
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    // ---------------------------------------------------------------- reportStep

    /** 건수, 확인할 것, 소요 시간을 로그와 지표로 남긴다 */
    @Bean
    Step reportStep(SettlementReporter reporter) {
        return new StepBuilder("reportStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    StepExecution step = contribution.getStepExecution();
                    reporter.report(LocalDate.parse(step.getJobParameters().getString("targetDate")), step.getJobExecution());
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    // ---------------------------------------------------------------- 공용 Writer

    /**
     * 거래·종류당 한 줄(PK (pg_tx_id, line_type)). 같은 날짜를 다시 돌리면 덮어쓰고,
     * 다른 날짜에 이미 정산된 줄은 건드리지 않는다(ADR 0030).
     */
    @Bean
    JdbcBatchItemWriter<SettlementLine> settlementLineWriter() {
        return new JdbcBatchItemWriterBuilder<SettlementLine>()
                .dataSource(dataSource)
                .sql("""
                        INSERT INTO settlement_detail (settle_date, pg_tx_id, organizer_id, payment_id, line_type,
                                                       gross_amount, platform_fee, pg_fee, net_amount)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) AS n
                        ON DUPLICATE KEY UPDATE
                            organizer_id = IF(settlement_detail.settle_date = n.settle_date, n.organizer_id, settlement_detail.organizer_id),
                            payment_id   = IF(settlement_detail.settle_date = n.settle_date, n.payment_id, settlement_detail.payment_id),
                            gross_amount = IF(settlement_detail.settle_date = n.settle_date, n.gross_amount, settlement_detail.gross_amount),
                            platform_fee = IF(settlement_detail.settle_date = n.settle_date, n.platform_fee, settlement_detail.platform_fee),
                            pg_fee       = IF(settlement_detail.settle_date = n.settle_date, n.pg_fee, settlement_detail.pg_fee),
                            net_amount   = IF(settlement_detail.settle_date = n.settle_date, n.net_amount, settlement_detail.net_amount)""")
                .itemPreparedStatementSetter((line, ps) -> {
                    ps.setObject(1, line.settleDate());
                    ps.setString(2, line.pgTxId());
                    ps.setLong(3, line.organizerId());
                    ps.setLong(4, line.paymentId());
                    ps.setString(5, line.type().name());
                    ps.setLong(6, line.gross());
                    ps.setLong(7, line.platformFee());
                    ps.setLong(8, line.pgFee());
                    ps.setLong(9, line.net());
                })
                .assertUpdates(false)
                .build();
    }
}
