package io.github.yho7177.ticketrush.settlement.admin;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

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
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 떠 있는 서버에서 nightlySettlementJob을 돌린다. 여기서 돌린 Job의 판정 지표는 Prometheus가 수집한다(ADR 0024).
 * 같은 날짜가 실패했으면 같은 JobInstance로 재시작되고, 이미 완료됐으면 거절한다.
 * 이 서버에서는 한 번에 하나씩 받은 순서대로 돈다. 앞 날짜가 끝나야 그 판매의 환불을 다음 날짜가 차감할 수 있다(ADR 0032).
 */
@Service
public class SettlementJobService {

    private static final Logger log = LoggerFactory.getLogger(SettlementJobService.class);

    /** 청크마다 갱신되므로 이만큼 조용하면 죽은 것으로 본다. 청크가 없는 합계·리포트 Step보다 길어야 한다 */
    private static final Duration SILENT_FOR = Duration.ofMinutes(5);

    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job job;
    // 몇 분 걸리는 Job을 HTTP 요청 스레드에서 기다리지 않는다
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("nightly-settlement").factory());
    /** 이 서버에서 돌고 있거나 차례를 기다리는 날짜 */
    private final Set<LocalDate> active = ConcurrentHashMap.newKeySet();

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
        if (active.contains(date) || last != null && last.running()) {
            throw new AlreadyRunningException(date);
        }
        if (last != null && "COMPLETED".equals(last.status())) {
            throw new AlreadyCompletedException(date);
        }
        active.add(date);
        executor.submit(() -> {
            try {
                JobExecution execution = jobOperator.start(job, parameters(date));
                log.info("nightlySettlementJob targetDate={} 끝: {}", date, execution.getStatus());
            } catch (Exception e) {
                log.error("nightlySettlementJob targetDate={} 시작 실패", date, e);
            } finally {
                active.remove(date);
            }
        });
        return last != null;
    }

    /**
     * 프로세스가 강제로 죽어 "실행 중"으로 남은 기록을 FAILED로 바꿔 재시작할 수 있게 한다. 이어 할 위치는 그대로다.
     * 살아 있는 실행을 복구하면 같은 날짜가 둘 돌게 되므로, 최근에 갱신된 실행은 거절한다.
     */
    public synchronized Execution recover(LocalDate date) {
        if (active.contains(date)) {
            throw new NotRecoverableException(date + " 정산 Job이 이 서버에서 살아 있습니다");
        }
        JobExecution e = findLast(date);
        if (e == null) {
            return null;
        }
        if (!e.isRunning()) {
            throw new NotRecoverableException(date + " 정산 Job은 실행 중이 아닙니다: " + e.getStatus());
        }
        LocalDateTime updated = Stream.concat(Stream.of(e.getLastUpdated()), e.getStepExecutions().stream().map(StepExecution::getLastUpdated))
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(e.getCreateTime());
        if (updated.isAfter(LocalDateTime.now().minus(SILENT_FOR))) {
            throw new NotRecoverableException("%s 정산 Job이 살아 있을 수 있습니다(마지막 갱신 %s). 갱신이 %d분 넘게 멈춘 뒤 복구할 수 있습니다"
                    .formatted(date, updated, SILENT_FOR.toMinutes()));
        }
        log.warn("nightlySettlementJob targetDate={} 실행 {} 복구: 마지막 갱신 {}", date, e.getId(), updated);
        return toExecution(jobOperator.recover(e));
    }

    public Execution lastExecution(LocalDate date) {
        JobExecution e = findLast(date);
        return e == null ? null : toExecution(e);
    }

    private JobExecution findLast(LocalDate date) {
        return jobRepository.getLastJobExecution(NightlySettlementJobConfig.JOB_NAME, parameters(date));
    }

    private static Execution toExecution(JobExecution e) {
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

    static final class NotRecoverableException extends RuntimeException {
        NotRecoverableException(String message) {
            super(message);
        }
    }

    static final class AlreadyCompletedException extends RuntimeException {
        AlreadyCompletedException(LocalDate date) {
            super(date + " 정산 Job은 이미 완료됐습니다(같은 날짜 = 같은 JobInstance)");
        }
    }
}
