package io.github.yho7177.ticketrush.settlement.reconcile;

import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * reconciliation_result 조회. 판정 Decider와 관리자 API가 같이 쓴다.
 */
@Repository
public class ReconciliationRepository {

    private final JdbcTemplate jdbc;

    public ReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 유형별 건수. idx_reconciliation_result_date_type 인덱스만 읽는다 */
    public ReconciliationSummary summary(LocalDate date) {
        Map<ReconciliationResultType, Long> counts = new EnumMap<>(ReconciliationResultType.class);
        jdbc.query("""
                SELECT result_type, COUNT(*) FROM reconciliation_result
                 WHERE settle_date = ? GROUP BY result_type""",
                rs -> {
                    counts.put(ReconciliationResultType.valueOf(rs.getString(1)), rs.getLong(2));
                }, date);
        return ReconciliationSummary.of(counts);
    }

    /**
     * 결과 목록. type이 null이면 불일치(MATCHED 아닌 것) 전부, 거래 번호 순(PK 순서).
     */
    public List<Row> find(LocalDate date, ReconciliationResultType type, String afterPgTxId, int limit) {
        String typeFilter = type == null ? "result_type <> 'MATCHED'" : "result_type = ?";
        Object[] args = type == null
                ? new Object[] {date, afterPgTxId, limit}
                : new Object[] {date, type.name(), afterPgTxId, limit};
        return jdbc.query("""
                SELECT pg_tx_id, payment_id, result_type, our_amount, pg_amount, our_status, pg_status, detail
                  FROM reconciliation_result
                 WHERE settle_date = ? AND %s AND pg_tx_id > ?
                 ORDER BY pg_tx_id
                 LIMIT ?""".formatted(typeFilter),
                (rs, i) -> new Row(rs.getString(1), rs.getObject(2, Long.class),
                        ReconciliationResultType.valueOf(rs.getString(3)), rs.getObject(4, Long.class),
                        rs.getObject(5, Long.class), rs.getString(6), rs.getString(7), rs.getString(8)),
                args);
    }

    public record Row(String pgTxId, Long paymentId, ReconciliationResultType resultType, Long ourAmount,
                      Long pgAmount, String ourStatus, String pgStatus, String detail) {
    }
}
