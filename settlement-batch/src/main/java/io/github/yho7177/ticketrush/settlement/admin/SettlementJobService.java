package io.github.yho7177.ticketrush.settlement.admin;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.yho7177.ticketrush.settlement.reconcile.NightlySettlementJobConfig;
import io.github.yho7177.ticketrush.settlement.reconcile.ReconciliationDecider;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 떠 있는 서버에서 nightlySettlementJob을 돌린다. 여기서 돌린 Job의 판정 지표는 Prometheus가 수집한다(ADR 0024).
 * 같은 날짜가 실패했으면 같은 JobInstance로 재시작되고, 이미 완료됐으면 거절한다.
 */
@Service
public class SettlementJobService {

    private static final Logger log = LoggerFactory.getLogger(SettlementJobService.class);

    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job job;
    // 몇 분 걸리는 Job을 HTTP 요청 스레드에서 기다리지 않는다
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public SettlementJobService(JobOperator jobOperator, JobRepository jobRepository,
                                @Qualifier("nightlySettlementJob") Job job) {
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.job = job;
    }

    public static JobParameters parameters(LocalDate date) {
        return new JobParametersBuilder().addString(NightlySettlementJobConfig.TARGET_DATE, date.toString())
                .toJobParameters();
    }

    /** @return 시작이면 false, 실패한 같은 날짜의 재시작이면 true */
    public synchronized boolean launch(LocalDate date) {
        Execution last = lastExecution(date);
        if (last != null && last.running()) {
            throw new AlreadyRunningException(date);
        }
        if (last != null && "COMPLETED".equals(last.status())) {
            throw new AlreadyCompletedException(date);
        }
        executor.submit(() -> {
            try {
                JobExecution execution = jobOperator.start(job, parameters(date));
                log.info("nightlySettlementJob targetDate={} 끝: {}", date, execution.getStatus());
            } catch (Exception e) {
                log.error("nightlySettlementJob targetDate={} 시작 실패", date, e);
            }
        });
        return last != null;
    }

    public Execution lastExecution(LocalDate date) {
        JobExecution e = jobRepository.getLastJobExecution(NightlySettlementJobConfig.JOB_NAME, parameters(date));
        if (e == null) {
            return null;
        }
        Object decision = e.getExecutionContext().get(ReconciliationDecider.CONTEXT_KEY);
        return new Execution(e.getId(), e.getStatus().name(), e.getExitStatus().getExitCode(), e.isRunning(),
                e.getStartTime(), e.getEndTime(), decision == null ? null : decision.toString());
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    public record Execution(long id, String status, String exitCode, boolean running, LocalDateTime startTime,
                            LocalDateTime endTime, String decision) {
    }

    static final class AlreadyRunningException extends RuntimeException {
        AlreadyRunningException(LocalDate date) {
            super(date + " 정산 Job이 이미 실행 중입니다");
        }
    }

    static final class AlreadyCompletedException extends RuntimeException {
        AlreadyCompletedException(LocalDate date) {
            super(date + " 정산 Job은 이미 완료됐습니다(같은 날짜 = 같은 JobInstance)");
        }
    }
}
