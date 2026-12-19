package io.github.yho7177.ticketrush.mockpg.generate;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;

/**
 * 우리 쪽 승인 결제 CSV(settlement-batch exportApprovedPaymentsStep)로 PG 거래 파일과 정답지를 만든다.
 * <p>
 * 입력 한 줄마다 {@code new Random(mix(seed, order_id))}로 불일치 여부를 정한다. 행마다 따로 정하므로
 * 같은 입력 · 같은 시드면 파일이 바이트까지 같고, 입력 순서를 바꿔도 각 거래의 운명은 그대로다.
 * <ul>
 *   <li>PG 거래 파일: 기존 mock-pg 실시간 CSV와 같은 형식 {@code pg-transactions-yyyy-MM-dd.csv}.
 *       정산 날짜 뒤에 들어온 환불의 취소 줄은 그 날짜의 파일로 간다</li>
 *   <li>정답지: {@code answer-key/pg-answer-key-yyyy-MM-dd.csv}에 일부러 넣은 불일치를 한 줄씩,
 *       {@code .summary.json}에 유형별 건수와 합계</li>
 * </ul>
 * 형식 설명: docs/pg-file-format.md
 */
public class PgFileGenerator {

    public static final String PG_HEADER = "pg_tx_id,tx_type,cancel_tx_id,order_id,amount,pg_fee,tx_at";
    public static final String ANSWER_HEADER = "result_type,pg_tx_id,order_id,our_amount,pg_amount,our_status,pg_status";
    static final String EXPORT_HEADER = "payment_id,order_id,pg_tx_id,amount,status,approved_at,refund_tx_id,refunded_at";
    /** PG에만 있는 거래의 주문 번호는 이 값부터. 우리 예매 id와 겹치지 않는다 */
    static final long PHANTOM_ORDER_BASE = 900_000_000_000L;
    private static final DateTimeFormatter COMPACT = DateTimeFormatter.BASIC_ISO_DATE;

    private final PgFileGeneratorProperties properties;
    private final BigDecimal feeRate;
    private final Path filesDir;

    public PgFileGenerator(PgFileGeneratorProperties properties, BigDecimal feeRate, Path filesDir) {
        this.properties = properties;
        this.feeRate = feeRate;
        this.filesDir = filesDir;
    }

    /** 생성 결과. counts는 유형별 정답지 건수(MATCHED 포함) */
    public record Summary(LocalDate date, long seed, long ourApproved, long ourApprovedAmount,
                          long pgApproveLines, long pgCancelLines, long pgApproveAmount, long pgFeeSum,
                          Map<ReconciliationResultType, Long> counts, Map<LocalDate, Long> filesWritten,
                          long elapsedMillis) {
    }

    public static Path exportFile(Path exportsDir, LocalDate date) {
        return exportsDir.resolve("approved-payments-" + date + ".csv");
    }

    public static Path pgFile(Path filesDir, LocalDate date) {
        return filesDir.resolve("pg-transactions-" + date + ".csv");
    }

    public static Path answerKeyFile(Path filesDir, LocalDate date) {
        return filesDir.resolve("answer-key").resolve("pg-answer-key-" + date + ".csv");
    }

    /**
     * @param overwrite false면 이미 있는 PG 파일을 덮어쓰지 않는다(실시간 거래 파일을 지우지 않게)
     */
    public Summary generate(LocalDate date, long seed, boolean overwrite) {
        long started = System.nanoTime();
        Path input = exportFile(properties.exportsDir(), date);
        if (Files.notExists(input)) {
            throw new IllegalArgumentException("승인 결제 파일이 없습니다: " + input);
        }
        if (!overwrite) {
            // 쓰기 전에 확인한다. 정산 날짜 뒤 환불은 최대 3일 뒤까지 있다(settlement-batch GenerationPlan)
            for (int i = 0; i <= 3; i++) {
                if (Files.exists(pgFile(filesDir, date.plusDays(i)))) {
                    throw new IllegalStateException("이미 있는 PG 파일입니다(덮어쓰려면 overwrite=true): " + pgFile(filesDir, date.plusDays(i)));
                }
            }
        }
        try (Writers out = new Writers(filesDir, overwrite);
             BufferedReader in = Files.newBufferedReader(input, StandardCharsets.UTF_8)) {
            String header = in.readLine();
            if (!EXPORT_HEADER.equals(header)) {
                throw new IllegalArgumentException("승인 결제 파일 형식이 다릅니다: " + header);
            }
            BufferedWriter answer = out.answerKey(date);
            Counter c = new Counter();
            String line;
            while ((line = in.readLine()) != null) {
                handle(Export.parse(line), date, seed, out, answer, c);
            }
            Summary summary = new Summary(date, seed, c.ourApproved, c.ourApprovedAmount, c.approveLines,
                    c.cancelLines, c.approveAmount, c.feeSum, c.counts, out.lineCounts(),
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
            out.summary(date, toJson(summary));
            return summary;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void handle(Export p, LocalDate date, long seed, Writers out, BufferedWriter answer, Counter c)
            throws IOException {
        c.ourApproved++;
        c.ourApprovedAmount += p.amount;
        LocalDateTime dayEnd = date.plusDays(1).atStartOfDay();
        boolean refundedToday = p.refundedAt != null && p.refundedAt.isBefore(dayEnd);
        String ourStatus = refundedToday ? "CANCELLED" : "APPROVED";

        Random r = new Random(mix(seed, p.orderId));
        double u = r.nextDouble();
        double a = properties.amountMismatchRate();
        double m = a + properties.missingInPgRate();
        double s = m + properties.statusMismatchRate();

        if (u < a) {
            // 100원 ~ 5,000원 차이, 위아래 반반
            long delta = 100L * (1 + r.nextInt(50)) * (r.nextBoolean() ? 1 : -1);
            long pgAmount = p.amount + delta;
            approve(out, c, p.pgTxId, p.orderId, pgAmount, p.approvedAt);
            if (p.refundedAt != null) {
                cancelLine(out, c, date, p.pgTxId, p.refundTxId, p.orderId, pgAmount, p.refundedAt);
            }
            answer(answer, c, ReconciliationResultType.AMOUNT_MISMATCH, p.pgTxId, p.orderId, p.amount, pgAmount,
                    ourStatus, refundedToday ? "CANCELLED" : "APPROVED");
        } else if (u < m) {
            // 승인 줄도, 나중의 취소 줄도 없다
            answer(answer, c, ReconciliationResultType.MISSING_IN_PG, p.pgTxId, p.orderId, p.amount, null,
                    ourStatus, "ABSENT");
        } else if (u < s && p.refundedAt == null) {
            // 우리는 승인, PG는 같은 날 취소
            approve(out, c, p.pgTxId, p.orderId, p.amount, p.approvedAt);
            LocalDateTime cancelAt = p.approvedAt.plusSeconds(1 + r.nextLong(secondsBefore(p.approvedAt, dayEnd)));
            cancelLine(out, c, date, p.pgTxId, cancelId(date, p.paymentId, "s"), p.orderId, p.amount, cancelAt);
            answer(answer, c, ReconciliationResultType.STATUS_MISMATCH, p.pgTxId, p.orderId, p.amount, p.amount,
                    "APPROVED", "CANCELLED");
        } else if (u < s && refundedToday) {
            // 우리는 같은 날 환불, PG는 승인 그대로(취소 줄 없음)
            approve(out, c, p.pgTxId, p.orderId, p.amount, p.approvedAt);
            answer(answer, c, ReconciliationResultType.STATUS_MISMATCH, p.pgTxId, p.orderId, p.amount, p.amount,
                    "CANCELLED", "APPROVED");
        } else {
            // 정상. 정산 날짜 뒤 환불로 뽑힌 상태 불일치도 여기로 온다(그날 대사로는 알 수 없어서)
            approve(out, c, p.pgTxId, p.orderId, p.amount, p.approvedAt);
            if (p.refundedAt != null) {
                cancelLine(out, c, date, p.pgTxId, p.refundTxId, p.orderId, p.amount, p.refundedAt);
            }
            c.counts.merge(ReconciliationResultType.MATCHED, 1L, Long::sum);
        }

        // 우리 쪽에 없는 거래: 위와 따로 뽑아, 이 결제 바로 뒤 시각에 끼워 넣는다
        if (r.nextDouble() < properties.missingInOursRate()) {
            long seq = ++c.phantoms;
            long orderId = PHANTOM_ORDER_BASE + seq;
            String pgTxId = "pg_%s_x%08d".formatted(date.format(COMPACT), seq);
            long amount = 1_000L * (50 + r.nextInt(151));
            LocalDateTime at = p.approvedAt.plusSeconds(1 + r.nextLong(secondsBefore(p.approvedAt, dayEnd)));
            approve(out, c, pgTxId, orderId, amount, at);
            answer(answer, c, ReconciliationResultType.MISSING_IN_OURS, pgTxId, orderId, null, amount,
                    "ABSENT", "APPROVED");
        }
    }

    private void approve(Writers out, Counter c, String pgTxId, long orderId, long amount,
                         LocalDateTime at) throws IOException {
        long fee = fee(amount);
        out.pg(at.toLocalDate()).write(pgTxId + ",APPROVE,," + orderId + "," + amount + "," + fee + "," + at + "\n");
        c.approveLines++;
        c.approveAmount += amount;
        c.feeSum += fee;
    }

    /** 취소 수수료는 0(전액 취소는 PG 수수료를 돌려준다, ADR 0019) */
    private void cancelLine(Writers out, Counter c, LocalDate date, String pgTxId, String cancelTxId, long orderId,
                            long amount, LocalDateTime at) throws IOException {
        out.pg(at.toLocalDate()).write(pgTxId + ",CANCEL," + cancelTxId + "," + orderId + "," + amount + ",0," + at + "\n");
        if (at.toLocalDate().equals(date)) {
            c.cancelLines++;
        }
    }

    private static void answer(BufferedWriter w, Counter c, ReconciliationResultType type, String pgTxId, long orderId,
                               Long ourAmount, Long pgAmount, String ourStatus, String pgStatus) throws IOException {
        if (type != ReconciliationResultType.MATCHED) {
            w.write(type + "," + pgTxId + "," + orderId + "," + (ourAmount == null ? "" : ourAmount) + ","
                    + (pgAmount == null ? "" : pgAmount) + "," + ourStatus + "," + pgStatus + "\n");
        }
        c.counts.merge(type, 1L, Long::sum);
    }

    long fee(long amount) {
        return BigDecimal.valueOf(amount).multiply(feeRate).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    private static String cancelId(LocalDate date, long paymentId, String tag) {
        return "pgc_%s_%s%08d".formatted(date.format(COMPACT), tag, paymentId);
    }

    /** at부터 end 직전까지 남은 초(최소 1). at + 1 + nextLong(이 값) 초는 end를 넘지 않는다 */
    private static long secondsBefore(LocalDateTime at, LocalDateTime end) {
        return Math.max(1, Duration.between(at, end).toSeconds() - 1);
    }

    /** SplitMix64 마무리 함수. settlement-batch GenerationPlan.mix와 같은 방식, 다른 상수(테이블 대신 PG) */
    static long mix(long seed, long orderId) {
        long z = seed * 0x9E3779B97F4A7C15L + 0x5047L * 0xD1B54A32D192ED03L + orderId;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static String toJson(Summary s) {
        StringBuilder counts = new StringBuilder();
        for (ReconciliationResultType t : ReconciliationResultType.values()) {
            counts.append(counts.isEmpty() ? "" : ", ").append('"').append(t).append("\": ").append(s.counts().getOrDefault(t, 0L));
        }
        StringBuilder files = new StringBuilder();
        s.filesWritten().forEach((d, n) -> files.append(files.isEmpty() ? "" : ", ").append("\"").append(d).append("\": ").append(n));
        return """
                {
                  "date": "%s",
                  "seed": %d,
                  "ourApproved": %d,
                  "ourApprovedAmount": %d,
                  "pgApproveLines": %d,
                  "pgCancelLinesSameDay": %d,
                  "pgApproveAmount": %d,
                  "pgFeeSum": %d,
                  "counts": {%s},
                  "pgFileLines": {%s}
                }
                """.formatted(s.date(), s.seed(), s.ourApproved(), s.ourApprovedAmount(), s.pgApproveLines(),
                s.pgCancelLines(), s.pgApproveAmount(), s.pgFeeSum(), counts, files);
    }

    // ---------------------------------------------------------------- 내부

    private record Export(long paymentId, long orderId, String pgTxId, long amount, String status,
                          LocalDateTime approvedAt, String refundTxId, LocalDateTime refundedAt) {

        static Export parse(String line) {
            String[] f = line.split(",", -1);
            if (f.length != 8) {
                throw new IllegalArgumentException("승인 결제 줄의 열이 8개가 아닙니다: " + line);
            }
            return new Export(Long.parseLong(f[0]), Long.parseLong(f[1]), f[2], Long.parseLong(f[3]), f[4],
                    LocalDateTime.parse(f[5]), f[6].isEmpty() ? null : f[6], f[7].isEmpty() ? null : LocalDateTime.parse(f[7]));
        }
    }

    private static final class Counter {
        long ourApproved, ourApprovedAmount, approveLines, cancelLines, approveAmount, feeSum, phantoms;
        final Map<ReconciliationResultType, Long> counts = new EnumMap<>(ReconciliationResultType.class);
    }

    /** 날짜별 PG 파일 writer. 정산 날짜 뒤 환불 때문에 여러 날짜 파일을 함께 연다 */
    private static final class Writers implements AutoCloseable {
        private final Path dir;
        private final boolean overwrite;
        private final Map<LocalDate, BufferedWriter> pg = new TreeMap<>();
        private final Map<LocalDate, Long> lines = new TreeMap<>();
        private BufferedWriter answer;

        Writers(Path dir, boolean overwrite) {
            this.dir = dir;
            this.overwrite = overwrite;
        }

        BufferedWriter pg(LocalDate date) throws IOException {
            BufferedWriter w = pg.get(date);
            if (w == null) {
                w = open(pgFile(dir, date));
                w.write(PG_HEADER + "\n");
                pg.put(date, w);
            }
            lines.merge(date, 1L, Long::sum);
            return w;
        }

        BufferedWriter answerKey(LocalDate date) throws IOException {
            answer = open(answerKeyFile(dir, date));
            answer.write(ANSWER_HEADER + "\n");
            return answer;
        }

        void summary(LocalDate date, String json) throws IOException {
            Path file = answerKeyFile(dir, date).resolveSibling("pg-answer-key-" + date + ".summary.json");
            Files.writeString(file, json, StandardCharsets.UTF_8);
        }

        Map<LocalDate, Long> lineCounts() {
            return lines;
        }

        private BufferedWriter open(Path file) throws IOException {
            Files.createDirectories(file.getParent());
            if (!overwrite && Files.exists(file)) {
                throw new IllegalStateException("이미 있는 파일입니다(덮어쓰려면 overwrite=true): " + file);
            }
            return Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        }

        @Override
        public void close() throws IOException {
            for (BufferedWriter w : pg.values()) {
                w.close();
            }
            if (answer != null) {
                answer.close();
            }
        }
    }
}
