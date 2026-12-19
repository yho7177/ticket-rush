package io.github.yho7177.ticketrush.settlement.reconcile;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.flow.FlowExecutionStatus;
import org.springframework.batch.core.job.flow.JobExecutionDecider;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

/**
 * 대사가 끝난 뒤 정산으로 넘어갈지 정한다. 불일치 비율이 기준(기본 1%)을 넘으면 HALT → Job FAILED.
 * <p>
 * 1%를 넘는 불일치는 개별 거래 문제가 아니라 파일이 잘렸거나 날짜가 틀린 경우일 가능성이 높아,
 * 그대로 정산하면 기획사 지급액이 크게 틀린다. 멈춘 Job은 같은 targetDate로 재시작하면
 * 적재·대사·판정을 처음부터 다시 한다(ADR 0024).
 */
public class ReconciliationDecider implements JobExecutionDecider {

    public static final FlowExecutionStatus CONTINUE = new FlowExecutionStatus("CONTINUE");
    public static final FlowExecutionStatus HALT = new FlowExecutionStatus("HALT");
    public static final String CONTEXT_KEY = "reconciliation";

    private static final Logger log = LoggerFactory.getLogger(ReconciliationDecider.class);

    private final ReconciliationRepository results;
    private final ReconciliationMetrics metrics;
    private final JobRepository jobRepository;
    private final BigDecimal threshold;

    public ReconciliationDecider(ReconciliationRepository results, ReconciliationMetrics metrics,
                                 JobRepository jobRepository, BigDecimal threshold) {
        this.results = results;
        this.metrics = metrics;
        this.jobRepository = jobRepository;
        this.threshold = threshold;
    }

    @Override
    public FlowExecutionStatus decide(JobExecution jobExecution, StepExecution stepExecution) {
        LocalDate date = NightlySettlementJobConfig.targetDate(jobExecution.getJobParameters());
        ReconciliationSummary summary = results.summary(date);
        boolean halt = summary.exceeds(threshold);

        // 운영자가 BATCH_JOB_EXECUTION_CONTEXT에서도 판정 근거를 볼 수 있게 남긴다
        Map<String, Object> decision = new LinkedHashMap<>();
        summary.counts().forEach((type, n) -> decision.put(type.name(), n));
        decision.put("total", summary.total());
        decision.put("mismatchRatio", summary.mismatchRatio().toPlainString());
        decision.put("threshold", threshold.toPlainString());
        decision.put("decision", halt ? HALT.getName() : CONTINUE.getName());
        ExecutionContext context = jobExecution.getExecutionContext();
        context.put(CONTEXT_KEY, decision.toString());
        jobRepository.updateExecutionContext(jobExecution);
        metrics.record(summary, halt);

        if (halt) {
            log.error("[대사 중단] targetDate={} 불일치 {} / {}건 = {} (기준 {}) → 정산하지 않고 Job을 멈춘다. 유형별 {}",
                    date, summary.mismatches(), summary.total(), percent(summary.mismatchRatio()), percent(threshold),
                    summary.counts());
            return HALT;
        }
        log.info("[대사 통과] targetDate={} 불일치 {} / {}건 = {} (기준 {}). 유형별 {}",
                date, summary.mismatches(), summary.total(), percent(summary.mismatchRatio()), percent(threshold),
                summary.counts());
        return CONTINUE;
    }

    private static String percent(BigDecimal ratio) {
        return ratio.movePointRight(2).stripTrailingZeros().toPlainString() + "%";
    }
}
