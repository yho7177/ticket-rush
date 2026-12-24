package io.github.yho7177.ticketrush.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * db/migration 스크립트(V1~V8)를 실제 MySQL 8.4에 적용해 스키마와 핵심 제약을 확인한다.
 * Docker가 없으면 건너뛴다.
 */
@Testcontainers(disabledWithoutDocker = true)
class SchemaMigrationTest {

    @Container
    static MySQLContainer mysql = new MySQLContainer("mysql:8.4");

    static MigrateResult migrateResult;

    @BeforeAll
    static void migrate() {
        migrateResult = Flyway.configure()
                .dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void 마이그레이션_8개가_모두_적용된다() {
        assertThat(migrateResult.success).isTrue();
        assertThat(migrateResult.migrationsExecuted).isEqualTo(8);
    }

    @Test
    void 예매_정산_테이블_12개가_생긴다() throws SQLException {
        assertThat(tableNames()).contains(
                "member", "organizer", "event", "ticket_grade", "reservation", "payment", "refund",
                "pg_transaction", "reconciliation_result", "settlement_detail", "settlement", "batch_skip_log");
    }

    @Test
    void Spring_Batch_메타_테이블이_생긴다() throws SQLException {
        assertThat(tableNames()).contains(
                "BATCH_JOB_INSTANCE", "BATCH_JOB_EXECUTION", "BATCH_JOB_EXECUTION_PARAMS",
                "BATCH_JOB_EXECUTION_CONTEXT", "BATCH_STEP_EXECUTION", "BATCH_STEP_EXECUTION_CONTEXT",
                "BATCH_JOB_INSTANCE_SEQ", "BATCH_JOB_EXECUTION_SEQ", "BATCH_STEP_EXECUTION_SEQ");
    }

    @Test
    void 같은_회원이_같은_공연에_판매_중인_예매를_두_건_만들면_예외가_난다() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            long memberId = insert(st, "INSERT INTO member (email, name, created_at) VALUES ('dup@test.io', '중복', NOW(6))");
            long eventId = seedEvent(st);
            long gradeId = insert(st, "INSERT INTO ticket_grade (event_id, name, price, total_quantity, remaining_quantity) "
                    + "VALUES (" + eventId + ", 'R', 150000, 10, 10)");

            st.executeUpdate(reservationSql(eventId, gradeId, memberId, "idem-1"));

            assertThatThrownBy(() -> st.executeUpdate(reservationSql(eventId, gradeId, memberId, "idem-2")))
                    .isInstanceOf(SQLIntegrityConstraintViolationException.class)
                    .hasMessageContaining("uk_reservation_event_active_member");

            // 만료되면 같은 회원이 다시 예매할 수 있다(V5)
            st.executeUpdate("UPDATE reservation SET status = 'EXPIRED' WHERE idempotency_key = 'idem-1'");
            st.executeUpdate(reservationSql(eventId, gradeId, memberId, "idem-2"));
        }
    }

    @Test
    void 같은_멱등키로_두_번_예매하면_예외가_난다() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            long m1 = insert(st, "INSERT INTO member (email, name, created_at) VALUES ('idem-a@test.io', 'A', NOW(6))");
            long m2 = insert(st, "INSERT INTO member (email, name, created_at) VALUES ('idem-b@test.io', 'B', NOW(6))");
            long eventId = seedEvent(st);
            long gradeId = insert(st, "INSERT INTO ticket_grade (event_id, name, price, total_quantity, remaining_quantity) "
                    + "VALUES (" + eventId + ", 'S', 99000, 10, 10)");

            st.executeUpdate(reservationSql(eventId, gradeId, m1, "same-key"));

            assertThatThrownBy(() -> st.executeUpdate(reservationSql(eventId, gradeId, m2, "same-key")))
                    .isInstanceOf(SQLIntegrityConstraintViolationException.class)
                    .hasMessageContaining("uk_reservation_idempotency_key");
        }
    }

    @Test
    void 잔여_수량이_음수가_되면_CHECK_제약으로_막힌다() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            long eventId = seedEvent(st);
            long gradeId = insert(st, "INSERT INTO ticket_grade (event_id, name, price, total_quantity, remaining_quantity) "
                    + "VALUES (" + eventId + ", 'A', 50000, 1, 1)");

            st.executeUpdate("UPDATE ticket_grade SET remaining_quantity = remaining_quantity - 1 WHERE id = " + gradeId);

            assertThatThrownBy(() -> st.executeUpdate(
                    "UPDATE ticket_grade SET remaining_quantity = remaining_quantity - 1 WHERE id = " + gradeId))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("ck_ticket_grade_remaining");
        }
    }

    @Test
    void 대사_결과는_거래당_한_행이고_다시_대사하면_유형까지_덮어쓴다() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            String upsert = "INSERT INTO reconciliation_result (settle_date, pg_tx_id, payment_id, result_type) "
                    + "VALUES ('2026-11-30', 'pg_v6_1', 1, '%s') AS n ON DUPLICATE KEY UPDATE result_type = n.result_type";
            st.executeUpdate(upsert.formatted("MISSING_IN_PG"));
            st.executeUpdate(upsert.formatted("MATCHED"));

            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*), MAX(result_type) FROM reconciliation_result WHERE pg_tx_id = 'pg_v6_1'")) {
                rs.next();
                assertThat(rs.getLong(1)).isEqualTo(1);
                assertThat(rs.getString(2)).isEqualTo("MATCHED");
            }
            assertThatThrownBy(() -> st.executeUpdate("INSERT INTO pg_transaction "
                    + "(settle_date, pg_tx_id, order_id, tx_type, amount, pg_fee, tx_at) "
                    + "VALUES ('2026-11-30', 'pg_v6_1', 1, 'REFUND', 1000, 0, NOW(6))"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("ck_pg_transaction_tx_type");
        }
    }

    @Test
    void 확정된_정산은_이월_등식이_맞아야_저장된다() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            long organizerId = insert(st, "INSERT INTO organizer (name, platform_fee_rate, created_at) VALUES ('이월', 0.0500, NOW(6))");
            st.executeUpdate("INSERT INTO settlement (settle_date, organizer_id, total_sales, total_refunds, platform_fee, "
                    + "pg_fee, payout_amount, status) VALUES ('2026-11-30', " + organizerId + ", 50, 0, 0, 0, 50, 'CALCULATED')");
            String confirm = "UPDATE settlement SET status = '%s', carry_in = %s, final_payout = %s, carry_out = %s, "
                    + "confirmed_at = NOW(6), paid_at = %s WHERE organizer_id = " + organizerId;

            for (String wrong : List.of(
                    "UPDATE settlement SET status = 'CONFIRMED' WHERE organizer_id = " + organizerId,   // 이월 값 없음
                    confirm.formatted("CONFIRMED", "-80", "0", "-31", "NULL"),   // 1원 어긋남
                    confirm.formatted("CONFIRMED", "-80", "-30", "0", "NULL"),   // 음수 지급
                    confirm.formatted("CONFIRMED", "-20", "50", "-20", "NULL"),  // 빼지 않고 지급
                    confirm.formatted("PAID", "-80", "0", "-30", "NOW(6)"))) {   // 줄 돈이 없는데 지급
                assertThatThrownBy(() -> st.executeUpdate(wrong)).as(wrong)
                        .isInstanceOf(SQLException.class).hasMessageContaining("ck_settlement_carryover");
            }
            assertThat(st.executeUpdate(confirm.formatted("CONFIRMED", "-80", "0", "-30", "NULL"))).isEqualTo(1);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    private static List<String> tableNames() throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection conn = connect();
             ResultSet rs = conn.getMetaData().getTables(conn.getCatalog(), null, "%", new String[] {"TABLE"})) {
            while (rs.next()) {
                names.add(rs.getString("TABLE_NAME"));
            }
        }
        return names;
    }

    private static long seedEvent(Statement st) throws SQLException {
        long organizerId = insert(st, "INSERT INTO organizer (name, platform_fee_rate, created_at) VALUES ('기획사', 0.0500, NOW(6))");
        return insert(st, "INSERT INTO event (organizer_id, title, venue, starts_at, sale_starts_at, sale_ends_at, status) "
                + "VALUES (" + organizerId + ", '공연', '공연장', NOW(6) + INTERVAL 30 DAY, NOW(6), NOW(6) + INTERVAL 7 DAY, 'ON_SALE')");
    }

    private static String reservationSql(long eventId, long gradeId, long memberId, String idempotencyKey) {
        return "INSERT INTO reservation (event_id, ticket_grade_id, member_id, quantity, status, expires_at, idempotency_key, created_at) "
                + "VALUES (" + eventId + ", " + gradeId + ", " + memberId + ", 1, 'PENDING_PAYMENT', NOW(6) + INTERVAL 10 MINUTE, '"
                + idempotencyKey + "', NOW(6))";
    }

    private static long insert(Statement st, String sql) throws SQLException {
        st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
        try (ResultSet keys = st.getGeneratedKeys()) {
            keys.next();
            return keys.getLong(1);
        }
    }
}
