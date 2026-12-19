package io.github.yho7177.ticketrush.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;
import io.github.yho7177.ticketrush.domain.settlement.PgTxType;
import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import io.github.yho7177.ticketrush.domain.settlement.SettlementLineType;
import io.github.yho7177.ticketrush.domain.settlement.SettlementStatus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 상태 enum 값이 Flyway 스키마의 CHECK 제약과 같은지 확인한다 (Docker 불필요).
 * 한쪽만 바꾸면 이 테스트가 깨진다.
 */
class StatusEnumSchemaTest {

    @ParameterizedTest(name = "{1} ↔ {0}")
    @CsvSource({
            "V1__create_ticketing_tables.sql,  ck_reservation_status,          reservation.ReservationStatus",
            "V1__create_ticketing_tables.sql,  ck_payment_status,              payment.PaymentStatus",
            "V2__create_settlement_tables.sql, ck_reconciliation_result_type,  settlement.ReconciliationResultType",
            "V2__create_settlement_tables.sql, ck_settlement_detail_line_type, settlement.SettlementLineType",
            "V2__create_settlement_tables.sql, ck_settlement_status,           settlement.SettlementStatus",
            "V6__reconciliation_columns.sql,   ck_pg_transaction_tx_type,      settlement.PgTxType"
    })
    void enum_값이_CHECK_제약과_같다(String migration, String constraint, String enumName) throws Exception {
        Class<?> type = Class.forName("io.github.yho7177.ticketrush.domain." + enumName);
        List<String> enumValues = Arrays.stream(type.getEnumConstants()).map(e -> ((Enum<?>) e).name()).toList();

        assertThat(checkValues(migration, constraint)).containsExactlyElementsOf(enumValues);
    }

    private static List<String> checkValues(String migration, String constraint) throws IOException {
        String sql;
        try (InputStream in = StatusEnumSchemaTest.class.getResourceAsStream("/db/migration/" + migration)) {
            assertThat(in).as(migration).isNotNull();
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher check = Pattern.compile(constraint + "\\s+CHECK\\s*\\([a-z_]+\\s+IN\\s*\\(([^)]*)\\)\\)").matcher(sql);
        assertThat(check.find()).as(constraint + " in " + migration).isTrue();

        Matcher literal = Pattern.compile("'([A-Z_]+)'").matcher(check.group(1));
        return literal.results().map(r -> r.group(1)).toList();
    }

    // 컴파일 시점에 enum이 존재하는지도 보장한다
    @SuppressWarnings("unused")
    private static final List<Class<? extends Enum<?>>> ENUMS = List.of(
            ReservationStatus.class, PaymentStatus.class, ReconciliationResultType.class,
            SettlementLineType.class, SettlementStatus.class, PgTxType.class);
}
