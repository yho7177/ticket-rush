package io.github.yho7177.ticketrush.settlement.settle;

import java.time.LocalDate;
import java.util.List;

import io.github.yho7177.ticketrush.domain.settlement.SettlementStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 기획사별 일 정산(settlement). summaryStep과 관리자 API가 같이 쓴다.
 * <pre>
 * total_sales   = SALE 줄 gross 합
 * total_refunds = REFUND 줄 gross 합의 크기(양수)
 * platform_fee, pg_fee = 두 종류 줄의 합(환불로 돌려준 수수료를 뺀 값)
 * payout_amount = net 합 = total_sales − total_refunds − platform_fee − pg_fee. 음수일 수 있다(ADR 0028)
 * </pre>
 */
@Repository
public class SettlementRepository {

    private final JdbcTemplate jdbc;

    public SettlementRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 그날 상세 줄을 기획사별로 합쳐 저장한다. 이미 확정·지급된 행(CONFIRMED, PAID)은 고치지 않는다 */
    void summarize(LocalDate date) {
        jdbc.update("""
                INSERT INTO settlement (settle_date, organizer_id, total_sales, total_refunds, platform_fee, pg_fee,
                                        payout_amount, status)
                SELECT * FROM (
                    SELECT settle_date, organizer_id,
                           SUM(IF(line_type = 'SALE', gross_amount, 0))    AS total_sales,
                           -SUM(IF(line_type = 'REFUND', gross_amount, 0)) AS total_refunds,
                           SUM(platform_fee) AS platform_fee, SUM(pg_fee) AS pg_fee, SUM(net_amount) AS payout_amount,
                           'CALCULATED' AS status
                      FROM settlement_detail
                     WHERE settle_date = ?
                     GROUP BY settle_date, organizer_id) n
                ON DUPLICATE KEY UPDATE
                    total_sales   = IF(settlement.status = 'CALCULATED', n.total_sales, settlement.total_sales),
                    total_refunds = IF(settlement.status = 'CALCULATED', n.total_refunds, settlement.total_refunds),
                    platform_fee  = IF(settlement.status = 'CALCULATED', n.platform_fee, settlement.platform_fee),
                    pg_fee        = IF(settlement.status = 'CALCULATED', n.pg_fee, settlement.pg_fee),
                    payout_amount = IF(settlement.status = 'CALCULATED', n.payout_amount, settlement.payout_amount)""",
                date);
    }

    public Totals totals(LocalDate date) {
        return jdbc.queryForObject("""
                SELECT COUNT(*), COALESCE(SUM(status <> 'CALCULATED'), 0), COALESCE(SUM(total_sales), 0),
                       COALESCE(SUM(total_refunds), 0), COALESCE(SUM(platform_fee), 0), COALESCE(SUM(pg_fee), 0),
                       COALESCE(SUM(payout_amount), 0)
                  FROM settlement WHERE settle_date = ?""",
                (rs, i) -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        rs.getLong(6), rs.getLong(7)), date);
    }

    /** 기획사 id 순 키셋 페이지 */
    public List<Row> find(LocalDate date, long afterOrganizerId, int limit) {
        return jdbc.query("""
                SELECT s.organizer_id, o.name, s.total_sales, s.total_refunds, s.platform_fee, s.pg_fee,
                       s.payout_amount, s.status
                  FROM settlement s JOIN organizer o ON o.id = s.organizer_id
                 WHERE s.settle_date = ? AND s.organizer_id > ?
                 ORDER BY s.organizer_id LIMIT ?""",
                (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        rs.getLong(6), rs.getLong(7), SettlementStatus.valueOf(rs.getString(8))),
                date, afterOrganizerId, limit);
    }

    /** @param locked 확정·지급되어 다시 계산해도 바뀌지 않는 기획사 수 */
    public record Totals(long organizers, long locked, long totalSales, long totalRefunds, long platformFee,
                         long pgFee, long payoutAmount) {
    }

    public record Row(long organizerId, String organizerName, long totalSales, long totalRefunds, long platformFee,
                      long pgFee, long payoutAmount, SettlementStatus status) {
    }
}
