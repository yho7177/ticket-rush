package io.github.yho7177.ticketrush.mockpg.generate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import io.github.yho7177.ticketrush.domain.settlement.ReconciliationResultType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PgFileGeneratorTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);
    private static final int ROWS = 100_000;

    @TempDir
    Path dir;

    /** 비율을 크게(각 1%) 잡아 유형마다 수백 건씩 나오게 한다 */
    private PgFileGenerator generator(Path out) {
        return new PgFileGenerator(new PgFileGeneratorProperties(dir.resolve("exports"), 0.01, 0.01, 0.01, 0.01),
                new BigDecimal("0.025"), out);
    }

    /** settlement-batch가 남기는 것과 같은 형식의 승인 결제 CSV. 환불 3%, 그중 20%는 1~3일 뒤 */
    private void writeExport() throws Exception {
        Path file = PgFileGenerator.exportFile(dir.resolve("exports"), DAY);
        Files.createDirectories(file.getParent());
        Random r = new Random(1);
        try (BufferedWriter w = Files.newBufferedWriter(file)) {
            w.write(PgFileGenerator.EXPORT_HEADER + "\n");
            for (long id = 1; id <= ROWS; id++) {
                LocalDateTime approved = DAY.atStartOfDay().plusSeconds(r.nextInt(86_000)).plusNanos(r.nextInt(1000) * 1_000_000L);
                long amount = 1_000L * (50 + r.nextInt(200));
                String refundId = "";
                String refundedAt = "";
                String status = "APPROVED";
                if (r.nextDouble() < 0.03) {
                    status = "CANCELLED";
                    refundId = "pgc_" + id;
                    refundedAt = (r.nextDouble() < 0.2
                            ? DAY.plusDays(1 + r.nextInt(3)).atTime(12, 0)
                            : approved.plusSeconds(1 + r.nextInt(300))).toString();
                }
                w.write(id + "," + id + ",pg_" + id + "," + amount + "," + status + "," + approved + "," + refundId + "," + refundedAt + "\n");
            }
        }
    }

    @Test
    void 정답지는_PG_파일을_실제로_대사한_결과와_같다() throws Exception {
        writeExport();
        Path out = dir.resolve("pg");
        PgFileGenerator.Summary summary = generator(out).generate(DAY, 42, false);

        Map<ReconciliationResultType, Set<String>> expected = reconcile(out);
        Map<ReconciliationResultType, Set<String>> answer = new TreeMap<>();
        List<String> answerLines = Files.readAllLines(PgFileGenerator.answerKeyFile(out, DAY));
        assertThat(answerLines.getFirst()).isEqualTo(PgFileGenerator.ANSWER_HEADER);
        for (String line : answerLines.subList(1, answerLines.size())) {
            String[] f = line.split(",", -1);
            answer.computeIfAbsent(ReconciliationResultType.valueOf(f[0]), k -> new TreeSet<>()).add(f[1]);
        }

        for (ReconciliationResultType type : ReconciliationResultType.values()) {
            if (type == ReconciliationResultType.MATCHED) {
                assertThat(summary.counts().get(type)).isEqualTo(expected.get(type).size());
            } else {
                assertThat(answer.get(type)).as(type.name()).isEqualTo(expected.get(type));
                assertThat(summary.counts().get(type)).isEqualTo(expected.get(type).size());
                // 1% ± 여유
                assertThat(expected.get(type).size()).as(type.name()).isBetween(ROWS / 200, ROWS * 2 / 100);
            }
        }
        assertThat(summary.ourApproved()).isEqualTo(ROWS);
    }

    @Test
    void 같은_입력과_시드면_파일이_바이트까지_같고_시드가_다르면_다르다() throws Exception {
        writeExport();
        generator(dir.resolve("a")).generate(DAY, 42, false);
        generator(dir.resolve("b")).generate(DAY, 42, false);
        generator(dir.resolve("c")).generate(DAY, 7, false);

        for (int i = 0; i <= 3; i++) {
            Path name = PgFileGenerator.pgFile(Path.of(""), DAY.plusDays(i));
            assertThat(Files.readAllBytes(dir.resolve("b").resolve(name))).isEqualTo(Files.readAllBytes(dir.resolve("a").resolve(name)));
        }
        Path answer = PgFileGenerator.answerKeyFile(Path.of(""), DAY);
        assertThat(Files.readAllBytes(dir.resolve("b").resolve(answer))).isEqualTo(Files.readAllBytes(dir.resolve("a").resolve(answer)));
        assertThat(Files.readAllBytes(dir.resolve("c").resolve(answer))).isNotEqualTo(Files.readAllBytes(dir.resolve("a").resolve(answer)));
    }

    @Test
    void 승인_수수료는_PG_금액의_2점5퍼센트_내림_취소는_0이고_늦은_환불은_그날_파일로_간다() throws Exception {
        writeExport();
        Path out = dir.resolve("pg");
        generator(out).generate(DAY, 42, false);

        for (String line : Files.readAllLines(PgFileGenerator.pgFile(out, DAY)).subList(1, 10_000)) {
            String[] f = line.split(",", -1);
            long expectedFee = f[1].equals("APPROVE") ? Long.parseLong(f[4]) * 25 / 1000 : 0;
            assertThat(Long.parseLong(f[5])).isEqualTo(expectedFee);
        }
        for (int i = 1; i <= 3; i++) {
            List<String> later = Files.readAllLines(PgFileGenerator.pgFile(out, DAY.plusDays(i)));
            assertThat(later).hasSizeGreaterThan(50);
            assertThat(later.subList(1, later.size())).allMatch(l -> l.contains(",CANCEL,"));
        }
    }

    @Test
    void 이미_있는_PG_파일은_덮어쓰지_않는다() throws Exception {
        writeExport();
        Path out = dir.resolve("pg");
        Files.createDirectories(out);
        Files.writeString(PgFileGenerator.pgFile(out, DAY.plusDays(1)), "live");

        assertThatThrownBy(() -> generator(out).generate(DAY, 42, false)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(PgFileGenerator.pgFile(out, DAY.plusDays(1)))).isEqualTo("live");
        assertThat(generator(out).generate(DAY, 42, true).ourApproved()).isEqualTo(ROWS);
    }

    /**
     * 6단계 대사를 가장 단순하게 흉내 낸다: 그날 기준으로 우리 결제와 그날 PG 파일을 pg_tx_id로 맞춘다.
     * 우리 상태 = 그날 안에 환불됐으면 CANCELLED, 아니면 APPROVED.
     */
    private Map<ReconciliationResultType, Set<String>> reconcile(Path out) throws Exception {
        Map<String, long[]> ours = new HashMap<>(); // pg_tx_id → {amount, cancelledToday}
        List<String> export = Files.readAllLines(PgFileGenerator.exportFile(dir.resolve("exports"), DAY));
        for (String line : export.subList(1, export.size())) {
            String[] f = line.split(",", -1);
            boolean cancelledToday = !f[7].isEmpty() && LocalDateTime.parse(f[7]).toLocalDate().equals(DAY);
            ours.put(f[2], new long[] {Long.parseLong(f[3]), cancelledToday ? 1 : 0});
        }
        Map<String, Long> pgApproved = new HashMap<>();
        Set<String> pgCancelled = new HashSet<>();
        List<String> pg = Files.readAllLines(PgFileGenerator.pgFile(out, DAY));
        for (String line : pg.subList(1, pg.size())) {
            String[] f = line.split(",", -1);
            if (f[1].equals("APPROVE")) {
                pgApproved.put(f[0], Long.parseLong(f[4]));
            } else {
                pgCancelled.add(f[0]);
            }
        }
        Map<ReconciliationResultType, Set<String>> result = new TreeMap<>();
        for (ReconciliationResultType t : ReconciliationResultType.values()) {
            result.put(t, new TreeSet<>());
        }
        ours.forEach((tx, v) -> {
            Long pgAmount = pgApproved.get(tx);
            ReconciliationResultType type;
            if (pgAmount == null) {
                type = ReconciliationResultType.MISSING_IN_PG;
            } else if (pgAmount != v[0]) {
                type = ReconciliationResultType.AMOUNT_MISMATCH;
            } else if (pgCancelled.contains(tx) != (v[1] == 1)) {
                type = ReconciliationResultType.STATUS_MISMATCH;
            } else {
                type = ReconciliationResultType.MATCHED;
            }
            result.get(type).add(tx);
        });
        pgApproved.keySet().stream().filter(tx -> !ours.containsKey(tx))
                .forEach(tx -> result.get(ReconciliationResultType.MISSING_IN_OURS).add(tx));
        return result;
    }
}
