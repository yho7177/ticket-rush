package io.github.yho7177.ticketrush.settlement.settle;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.listener.SkipListener;
import org.springframework.batch.core.step.skip.SkipLimitExceededException;
import org.springframework.batch.core.step.skip.SkipPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 데이터 오류만 건너뛰고 batch_skip_log에 남긴다. 한도는 파티션·Step별이 아니라 그날 전체 건수로 센다(ADR 0031).
 */
@Component
@StepScope
public class SettlementSkips implements SkipPolicy, SkipListener<Object, SettlementLine> {

    private static final Logger log = LoggerFactory.getLogger(SettlementSkips.class);
    // 파티션들이 같은 건수를 보고 함께 한도를 넘지 않게 기록과 건수 확인을 하나씩 한다
    private static final ReentrantLock RECORD_LOCK = new ReentrantLock();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTransaction;
    private final int limit;
    private final LocalDate date;
    private final String stepName;
    private final long jobExecutionId;

    public SettlementSkips(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, SettlementProperties properties,
                           @Value("#{jobParameters['targetDate']}") String targetDate,
                           @Value("#{stepExecution.stepName}") String stepName,
                           @Value("#{stepExecution.jobExecutionId}") long jobExecutionId) {
        this.jdbc = jdbc;
        // 청크 트랜잭션은 롤백될 수 있고, 다른 파티션이 커밋한 건수도 보이지 않는다
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.limit = properties.skipLimit();
        this.date = LocalDate.parse(targetDate);
        // 파티션이 바뀌어도 같은 거래는 한 행이 되게 "saleDetailWorker:p3"에서 파티션을 뗀다
        this.stepName = stepName.replaceFirst(":.*", "");
        this.jobExecutionId = jobExecutionId;
    }

    @Override
    public boolean shouldSkip(Throwable t, long stepSkipCount) {
        if (t instanceof DataIntegrityViolationException) {
            // 청크 INSERT가 실패한 시점에는 어느 거래인지 모른다. 한 건씩 다시 쓰며 찾은 뒤 record가 한도를 확인한다
            return true;
        }
        if (!(t instanceof SettlementDataException e)) {
            return false;
        }
        boolean allowed = newTransaction.execute(tx -> count() < limit || alreadyLogged(e.pgTxId()));
        if (!allowed) {
            throw new SkipLimitExceededException(limit, t);
        }
        return true;
    }

    @Override
    public void onSkipInProcess(Object item, Throwable t) {
        record(((SettlementDataException) t).pgTxId(), "PROCESS", t);
    }

    @Override
    public void onSkipInWrite(SettlementLine line, Throwable t) {
        record(line.pgTxId(), "WRITE", t);
    }

    private void record(String pgTxId, String phase, Throwable t) {
        RECORD_LOCK.lock();
        try {
            newTransaction.executeWithoutResult(tx -> {
                jdbc.update("""
                        INSERT INTO batch_skip_log (settle_date, step_name, item_key, phase, error_type, message,
                                                    job_execution_id, skipped_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) AS n
                        ON DUPLICATE KEY UPDATE phase = n.phase, error_type = n.error_type, message = n.message,
                                                job_execution_id = n.job_execution_id, skipped_at = n.skipped_at""",
                        date, stepName, pgTxId, phase, t.getClass().getSimpleName(), abbreviate(t.getMessage()),
                        jobExecutionId, LocalDateTime.now());
                if (count() > limit) {
                    // 예외로 이 기록은 롤백된다. 테이블에는 실제로 건너뛴 거래만 남는다
                    throw new SkipLimitExceededException(limit, t);
                }
            });
        } finally {
            RECORD_LOCK.unlock();
        }
        log.warn("[정산 skip] targetDate={} {} {} {}: {}", date, stepName, phase, pgTxId, t.getMessage());
    }

    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM batch_skip_log WHERE settle_date = ?", Long.class, date);
    }

    private boolean alreadyLogged(String pgTxId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM batch_skip_log WHERE settle_date = ? AND step_name = ? AND item_key = ?""",
                Long.class, date, stepName, pgTxId) > 0;
    }

    private static String abbreviate(String message) {
        return message == null || message.length() <= 500 ? message : message.substring(0, 500);
    }
}
