package io.github.yho7177.ticketrush.settlement.settle;

import java.time.LocalDate;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.database.AbstractPagingItemReader;
import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 측정 전용(data-gen/run-settlement.ps1). {@code settlement.experiment}를 줄 때만 켜지고, 운영에서는 쓰지 않는다.
 * <ul>
 *   <li>{@code partition}: 운영과 같은 saleDetailStep. grid-size 1이면 단일 스레드다</li>
 *   <li>{@code multi-threaded}: Reader 하나를 스레드 grid-size개가 나눠 읽는다. 읽은 순서와 커밋 순서가 달라 이어 하기를 할 수 없다</li>
 *   <li>{@code offset}: 키셋 대신 LIMIT/OFFSET으로 읽는다. grid-size 1로만 쓴다</li>
 * </ul>
 */
@Configuration
@ConditionalOnProperty("settlement.experiment")
public class SaleStepExperimentConfig {

    /** 저장된 대사 결과로 판매 Step만 돌린다. 같은 날짜를 여러 번 재려고 JobParameter run을 더 받는다 */
    @Bean
    Job saleDetailJob(JobRepository jobRepository, Step saleDetailStep) {
        return new JobBuilder("saleDetailJob", jobRepository).start(saleDetailStep).build();
    }

    // 스레드마다 청크 하나를 맡는 방식은 이전 청크 구현에만 있다. Batch 6의 새 구현은 가공만 나눠 한다
    @SuppressWarnings("removal")
    @Bean("saleDetailStep")
    @ConditionalOnProperty(name = "settlement.experiment", havingValue = "multi-threaded")
    Step multiThreadedSaleDetailStep(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                                     AbstractPagingItemReader<SaleRow> saleReader,
                                     ItemProcessor<SaleRow, SettlementLine> saleProcessor,
                                     JdbcBatchItemWriter<SettlementLine> settlementLineWriter,
                                     SettlementProperties properties) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("settle-");
        executor.setVirtualThreads(true);
        executor.setConcurrencyLimit(properties.gridSize());
        return new StepBuilder("saleDetailStep", jobRepository)
                .<SaleRow, SettlementLine>chunk(properties.chunkSize(), transactionManager)
                .reader(saleReader)
                .processor(saleProcessor)
                .writer(settlementLineWriter)
                .taskExecutor(executor)
                .build();
    }

    @Bean("saleReader")
    @StepScope
    @ConditionalOnProperty(name = "settlement.experiment", havingValue = "offset")
    OffsetSaleReader offsetSaleReader(DataSource dataSource, SettlementProperties properties,
                                      @Value("#{jobParameters['targetDate']}") String targetDate) {
        return new OffsetSaleReader(dataSource, LocalDate.parse(targetDate), properties.chunkSize());
    }

    static class OffsetSaleReader extends AbstractPagingItemReader<SaleRow> {

        private final JdbcTemplate jdbc;
        private final LocalDate date;

        OffsetSaleReader(DataSource dataSource, LocalDate date, int pageSize) {
            this.jdbc = new JdbcTemplate(dataSource);
            this.date = date;
            setName("saleReader");
            setPageSize(pageSize);
        }

        @Override
        protected void doReadPage() {
            results = List.copyOf(jdbc.query("SELECT " + SettlementStepConfig.SALE_COLUMNS + " FROM " + SettlementStepConfig.SALE_TABLES
                            + " WHERE r.settle_date = ? AND r.result_type = 'MATCHED' ORDER BY r.pg_tx_id LIMIT ? OFFSET ?",
                    SettlementStepConfig.SALE_ROW, date, getPageSize(), (long) getPage() * getPageSize()));
        }
    }
}
