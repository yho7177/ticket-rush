package io.github.yho7177.ticketrush.mockpg;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.springframework.stereotype.Component;

/**
 * 승인·취소 거래를 날짜별 CSV로 남긴다: {filesDir}/pg-transactions-yyyy-MM-dd.csv
 * 6단계 대사 배치가 이 파일을 읽어 pg_transaction에 싣는다.
 * <pre>
 * pg_tx_id,tx_type,cancel_tx_id,order_id,amount,pg_fee,tx_at
 * pg_...,APPROVE,,42,100000,2500,2026-12-18T10:00:00.123
 * pg_...,CANCEL,pgc_...,42,100000,0,2026-12-18T10:05:00.456
 * </pre>
 * 취소 행의 pg_tx_id는 원 승인 거래 id다(가맹점 payment.pg_tx_id와 맞춘다). 취소 시 PG 수수료는 돌려주지 않는다고 본다(0).
 */
@Component
public class PgFileWriter {

    static final String HEADER = "pg_tx_id,tx_type,cancel_tx_id,order_id,amount,pg_fee,tx_at";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    private final Path dir;

    public PgFileWriter(MockPgProperties properties) {
        this.dir = properties.filesDir();
    }

    public void approved(PgTransaction tx) {
        append(tx.approvedAt(), String.join(",", tx.pgTxId(), "APPROVE", "", Long.toString(tx.orderId()),
                Long.toString(tx.amount()), Long.toString(tx.pgFee()), tx.approvedAt().toString()));
    }

    public void cancelled(PgTransaction tx) {
        append(tx.cancelledAt(), String.join(",", tx.pgTxId(), "CANCEL", tx.cancelTxId(), Long.toString(tx.orderId()),
                Long.toString(tx.amount()), "0", tx.cancelledAt().toString()));
    }

    public Path fileFor(LocalDateTime at) {
        return dir.resolve("pg-transactions-" + at.format(DATE) + ".csv");
    }

    /** 여러 스레드가 같은 파일에 쓰므로 직렬화한다. 한 줄 단위로 바로 flush된다. */
    private synchronized void append(LocalDateTime at, String line) {
        Path file = fileFor(at);
        try {
            Files.createDirectories(dir);
            if (Files.notExists(file)) {
                Files.writeString(file, HEADER + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            }
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("PG 거래 파일 기록 실패: " + file, e);
        }
    }
}
