package io.github.yho7177.ticketrush.settlement.generate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToLongFunction;

import javax.sql.DataSource;

import io.github.yho7177.ticketrush.domain.event.EventStatus;
import io.github.yho7177.ticketrush.settlement.generate.GenerationPlan.Sale;
import org.springframework.batch.core.configuration.annotation.JobScope;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.database.ItemPreparedStatementSetter;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
import org.springframework.batch.infrastructure.item.database.builder.JdbcCursorItemReaderBuilder;
import org.springframework.batch.infrastructure.item.file.FlatFileItemWriter;
import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemWriterBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 정산을 잴 수 있는 하루치 데이터를 만드는 작업(5단계).
 * <pre>
 * JobParameter: date=2026-11-30 seed=42 count=3000000
 *
 * checkEmptyStep → organizerStep → eventStep → ticketGradeStep → memberStep
 *   → reservationStep → paymentStep → refundStep → remainingQuantityStep → orphanCheckStep → exportApprovedPaymentsStep
 * </pre>
 * 생성 Step은 모두 "id 1..N 생성 Reader → JdbcBatchItemWriter"다. 드라이버의 rewriteBatchedStatements=true가
 * 청크 하나(기본 2,000행)를 다중 행 INSERT 한 문장으로 바꿔 보낸다. id를 직접 넣어 실행할 때마다 같은 id가 된다.
 */
@Configuration
public class DataGenerationJobConfig {

    public static final String JOB_NAME = "dataGenerationJob";

    private final JobRepository jobRepository;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final GenerationProperties properties;

    public DataGenerationJobConfig(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                                   DataSource dataSource, GenerationProperties properties) {
        this.jobRepository = jobRepository;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.properties = properties;
    }

    @Bean
    Job dataGenerationJob(JobPlan plan, Step exportApprovedPaymentsStep) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .validator(new DefaultJobParametersValidator(new String[] {"date", "seed", "count"}, new String[0]))
                .start(checkEmptyStep())
                .next(generate("organizerStep", plan, p -> p.organizers(), GenerationPlan::organizer, organizerWriter()))
                .next(generate("eventStep", plan, p -> p.events(), GenerationPlan::event, eventWriter()))
                .next(generate("ticketGradeStep", plan, GenerationPlan::gradeCount, GenerationPlan::grade, gradeWriter()))
                .next(generate("memberStep", plan, p -> p.members(), GenerationPlan::member, memberWriter()))
                .next(generate("reservationStep", plan, GenerationPlan::count, GenerationPlan::sale, reservationWriter()))
                .next(generate("paymentStep", plan, GenerationPlan::count, GenerationPlan::sale, paymentWriter()))
                .next(refundStep(plan))
                .next(remainingQuantityStep())
                .next(orphanCheckStep())
                .next(exportApprovedPaymentsStep)
                .build();
    }

    @Bean
    @JobScope
    JobPlan jobPlan(@Value("#{jobParameters['date']}") String date,
                    @Value("#{jobParameters['seed']}") String seed,
                    @Value("#{jobParameters['count']}") String count) {
        return new JobPlan(date, seed, count, properties);
    }

    // ---------------------------------------------------------------- Step

    /** 같은 id를 다시 넣지 않게, 빈 DB에서만 시작한다. DB 초기화는 실행 스크립트가 한다(data-gen/run-data-generation.ps1) */
    private Step checkEmptyStep() {
        return new StepBuilder("checkEmptyStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
                    for (String table : new String[] {"organizer", "member", "reservation", "payment", "refund"}) {
                        Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM " + table + " LIMIT 1) t", Long.class);
                        if (rows != null && rows > 0) {
                            throw new IllegalStateException(table + "에 이미 데이터가 있습니다. 빈 DB에서 실행하세요");
                        }
                    }
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    /** 생성 Step 하나: id 1..total → 행 → INSERT */
    private <T> Step generate(String name, JobPlan plan, ToLongFunction<GenerationPlan> total,
                              RowFactory<T> row, ItemWriter<T> writer) {
        // Reader는 Step이 열릴 때 계획을 한 번 꺼내고, 그 뒤로는 행마다 record 메서드를 바로 부른다
        GenerationPlan[] current = new GenerationPlan[1];
        SequenceReader<T> reader = new SequenceReader<>(name + ".reader",
                () -> total.applyAsLong(current[0] = plan.get()),
                id -> row.create(current[0], id));
        return new StepBuilder(name, jobRepository)
                .<T, T>chunk(properties.chunkSize())
                .reader(reader)
                .writer(writer)
                .transactionManager(transactionManager)
                .build();
    }

    /** 환불: 결제 id 1..N을 다시 계산해 환불로 정해진 결제만 남긴다(약 3%) */
    private Step refundStep(JobPlan plan) {
        GenerationPlan[] current = new GenerationPlan[1];
        SequenceReader<Sale> reader = new SequenceReader<>("refundStep.reader",
                () -> (current[0] = plan.get()).count(),
                id -> current[0].sale(id));
        return new StepBuilder("refundStep", jobRepository)
                .<Sale, Sale>chunk(properties.chunkSize())
                .reader(reader)
                .processor(sale -> sale.refunded() ? sale : null)
                .writer(refundWriter())
                .transactionManager(transactionManager)
                .build();
    }

    /** 남은 수량 = 총 수량 − 판매 중(결제 대기·확정) 예매 수량. 환불된 예매의 좌석은 돌아온 것으로 본다 */
    private Step remainingQuantityStep() {
        return new StepBuilder("remainingQuantityStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    int updated = new JdbcTemplate(dataSource).update("""
                            UPDATE ticket_grade g
                              JOIN (SELECT ticket_grade_id, SUM(quantity) AS sold
                                      FROM reservation
                                     WHERE status IN ('PENDING_PAYMENT', 'CONFIRMED')
                                     GROUP BY ticket_grade_id) s ON s.ticket_grade_id = g.id
                               SET g.remaining_quantity = g.total_quantity - s.sold
                            """);
                    contribution.incrementWriteCount(updated);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    /**
     * 고아 행 검사. 생성 작업은 FK 검사를 끄고 쓰므로(generate 프로필, ADR 0022) FK가 하던 확인을 여기서 한 번에 한다.
     * 하나라도 있으면 작업을 실패시킨다. SQL: generate/orphan-check.sql
     */
    private Step orphanCheckStep() {
        return new StepBuilder("orphanCheckStep", jobRepository)
                .tasklet((contribution, chunkContext) -> {
                    String sql = new ClassPathResource("generate/orphan-check.sql").getContentAsString(StandardCharsets.UTF_8);
                    Map<String, Object> counts = new JdbcTemplate(dataSource).queryForMap(sql);
                    chunkContext.getStepContext().getStepExecution().getExecutionContext().put("orphans", counts.toString());
                    Map<String, Object> found = new LinkedHashMap<>();
                    counts.forEach((check, n) -> {
                        if (((Number) n).longValue() != 0) {
                            found.put(check, n);
                        }
                    });
                    if (!found.isEmpty()) {
                        throw new IllegalStateException("고아 행이 있습니다: " + found);
                    }
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    /** 그날 승인된 결제(뒤에 환불된 것 포함)를 승인 시각 순으로 CSV에 남긴다. mock-pg가 이 파일로 PG 거래 파일을 만든다 */
    @Bean
    Step exportApprovedPaymentsStep(JdbcCursorItemReader<ApprovedPayment> approvedPaymentReader,
                                    FlatFileItemWriter<ApprovedPayment> approvedPaymentWriter) {
        return new StepBuilder("exportApprovedPaymentsStep", jobRepository)
                .<ApprovedPayment, ApprovedPayment>chunk(properties.chunkSize() * 5)
                .reader(approvedPaymentReader)
                .writer(approvedPaymentWriter)
                .transactionManager(transactionManager)
                .build();
    }

    @Bean
    @StepScope
    JdbcCursorItemReader<ApprovedPayment> approvedPaymentReader(@Value("#{jobParameters['date']}") String date) {
        LocalDate day = LocalDate.parse(date);
        return new JdbcCursorItemReaderBuilder<ApprovedPayment>()
                .name("approvedPaymentReader")
                .dataSource(dataSource)
                .sql("""
                        SELECT p.id, p.reservation_id, p.pg_tx_id, p.amount, p.status, p.approved_at,
                               r.pg_refund_tx_id, r.refunded_at
                          FROM payment p
                          LEFT JOIN refund r ON r.payment_id = p.id
                         WHERE p.approved_at >= ? AND p.approved_at < ?
                         ORDER BY p.approved_at, p.id
                        """)
                .queryArguments(day.atStartOfDay(), day.plusDays(1).atStartOfDay())
                // MySQL 드라이버는 fetchSize가 Integer.MIN_VALUE일 때만 행을 스트리밍한다(아니면 300만 행을 메모리에 다 올린다)
                .fetchSize(Integer.MIN_VALUE)
                .verifyCursorPosition(false)
                .rowMapper((rs, i) -> new ApprovedPayment(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getObject(6, java.time.LocalDateTime.class), rs.getString(7),
                        rs.getObject(8, java.time.LocalDateTime.class)))
                .build();
    }

    @Bean
    @StepScope
    FlatFileItemWriter<ApprovedPayment> approvedPaymentWriter(@Value("#{jobParameters['date']}") String date)
            throws IOException {
        Path file = exportFile(properties.exportDir(), LocalDate.parse(date));
        Files.createDirectories(file.getParent());
        return new FlatFileItemWriterBuilder<ApprovedPayment>()
                .name("approvedPaymentWriter")
                .resource(new FileSystemResource(file))
                .encoding("UTF-8")
                .lineSeparator("\n")
                .shouldDeleteIfExists(true)
                .headerCallback(w -> w.write(ApprovedPayment.HEADER))
                .lineAggregator(ApprovedPayment::toCsv)
                .build();
    }

    public static Path exportFile(Path dir, LocalDate date) {
        return dir.resolve("approved-payments-" + date + ".csv");
    }

    // ---------------------------------------------------------------- Writer (다중 행 INSERT)

    private <T> ItemWriter<T> insert(String sql, ItemPreparedStatementSetter<T> setter) {
        return new JdbcBatchItemWriterBuilder<T>()
                .dataSource(dataSource)
                .sql(sql)
                .itemPreparedStatementSetter(setter)
                // rewriteBatchedStatements로 합친 INSERT는 행별 결과 대신 SUCCESS_NO_INFO를 돌려준다
                .assertUpdates(false)
                .build();
    }

    private ItemWriter<GenerationPlan.Organizer> organizerWriter() {
        return insert("INSERT INTO organizer (id, name, platform_fee_rate, created_at) VALUES (?, ?, ?, ?)",
                (o, ps) -> {
                    ps.setLong(1, o.id());
                    ps.setString(2, o.name());
                    ps.setBigDecimal(3, o.platformFeeRate());
                    ps.setObject(4, o.createdAt());
                });
    }

    private ItemWriter<GenerationPlan.Event> eventWriter() {
        return insert("""
                INSERT INTO event (id, organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", (e, ps) -> {
            ps.setLong(1, e.id());
            ps.setLong(2, e.organizerId());
            ps.setString(3, e.title());
            ps.setString(4, e.venue());
            ps.setObject(5, e.startsAt());
            ps.setObject(6, e.saleStartsAt());
            ps.setObject(7, e.saleEndsAt());
            ps.setString(8, EventStatus.OPEN.name());
        });
    }

    private ItemWriter<GenerationPlan.Grade> gradeWriter() {
        return insert("""
                INSERT INTO ticket_grade (id, event_id, name, price, total_quantity, remaining_quantity, version)
                VALUES (?, ?, ?, ?, ?, ?, 0)""", (g, ps) -> {
            ps.setLong(1, g.id());
            ps.setLong(2, g.eventId());
            ps.setString(3, g.name());
            ps.setLong(4, g.price());
            ps.setInt(5, g.totalQuantity());
            ps.setInt(6, g.totalQuantity());
        });
    }

    private ItemWriter<GenerationPlan.Member> memberWriter() {
        return insert("INSERT INTO member (id, email, name, created_at) VALUES (?, ?, ?, ?)", (m, ps) -> {
            ps.setLong(1, m.id());
            ps.setString(2, m.email());
            ps.setString(3, m.name());
            ps.setObject(4, m.createdAt());
        });
    }

    private ItemWriter<Sale> reservationWriter() {
        return insert("""
                INSERT INTO reservation (id, event_id, ticket_grade_id, member_id, quantity, status, expires_at,
                                         idempotency_key, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", (s, ps) -> {
            ps.setLong(1, s.id());
            ps.setLong(2, s.eventId());
            ps.setLong(3, s.gradeId());
            ps.setLong(4, s.memberId());
            ps.setInt(5, s.quantity());
            ps.setString(6, s.reservationStatus().name());
            ps.setObject(7, s.reservedAt().plusMinutes(10));
            ps.setString(8, "gen-" + s.id());
            ps.setObject(9, s.reservedAt());
        });
    }

    /** 결제 id = 예매 id (예매 1:1 결제) */
    private ItemWriter<Sale> paymentWriter() {
        return insert("""
                INSERT INTO payment (id, reservation_id, pg_tx_id, amount, status, approved_at, cancelled_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", (s, ps) -> {
            ps.setLong(1, s.id());
            ps.setLong(2, s.id());
            ps.setString(3, s.pgTxId());
            ps.setLong(4, s.amount());
            ps.setString(5, s.paymentStatus().name());
            ps.setObject(6, s.approvedAt());
            ps.setObject(7, s.refundedAt());
            ps.setObject(8, s.reservedAt());
        });
    }

    /** 전액 환불만 있다(mock-pg가 전액 취소만 지원). 환불 id는 AUTO_INCREMENT, 결제 id 순서로 들어간다 */
    private ItemWriter<Sale> refundWriter() {
        return insert("""
                INSERT INTO refund (payment_id, amount, pg_refund_tx_id, reason, refunded_at)
                VALUES (?, ?, ?, ?, ?)""", (s, ps) -> {
            ps.setLong(1, s.id());
            ps.setLong(2, s.amount());
            ps.setString(3, s.refundTxId());
            ps.setString(4, "고객 요청");
            ps.setObject(5, s.refundedAt());
        });
    }

    @FunctionalInterface
    interface RowFactory<T> {
        T create(GenerationPlan plan, long id);
    }
}
