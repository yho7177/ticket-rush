package io.github.yho7177.ticketrush.mockpg;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.github.yho7177.ticketrush.mockpg.PgService.Approval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PgServiceTest {

    @TempDir
    Path dir;

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-18T01:00:00Z"), ZoneId.of("Asia/Seoul"));

    private PgService service(double failureRate, double timeoutRate, double duplicateWebhookRate, String webhookUrl) {
        MockPgProperties p = new MockPgProperties(Duration.ZERO, Duration.ZERO, timeoutRate, Duration.ofSeconds(5),
                failureRate, duplicateWebhookRate, webhookUrl, Duration.ZERO, new BigDecimal("0.025"), dir);
        return new PgService(p, new PgFileWriter(p), new WebhookSender(p), clock);
    }

    private List<String> csvLines() throws Exception {
        return Files.readAllLines(dir.resolve("pg-transactions-2026-12-18.csv"));
    }

    @Test
    void 승인하면_수수료를_내림으로_계산하고_CSV에_남긴다() throws Exception {
        PgService pg = service(0, 0, 0, "");

        Approval result = pg.approve(42, 100_001);

        assertThat(result).isInstanceOf(Approval.Approved.class);
        PgTransaction tx = ((Approval.Approved) result).tx();
        assertThat(tx.pgFee()).isEqualTo(2_500); // 100,001 × 2.5% = 2,500.025 → 2,500
        assertThat(csvLines()).containsExactly(PgFileWriter.HEADER,
                tx.pgTxId() + ",APPROVE,,42,100001,2500,2026-12-18T10:00");
    }

    @Test
    void 같은_주문_번호로_다시_승인하면_거절한다() {
        PgService pg = service(0, 0, 0, "");
        pg.approve(42, 1000);

        assertThat(pg.approve(42, 1000)).isInstanceOf(Approval.Duplicate.class);
    }

    @Test
    void 같은_주문이_동시에_20번_와도_승인은_1건() throws Exception {
        PgService pg = service(0, 0, 0, "");
        AtomicInteger approved = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                executor.submit(() -> {
                    start.await();
                    if (pg.approve(7, 1000) instanceof Approval.Approved) {
                        approved.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
        }
        assertThat(approved).hasValue(1);
        assertThat(csvLines()).hasSize(2);
    }

    @Test
    void 거절된_주문은_다시_시도할_수_있고_CSV에_남지_않는다() throws Exception {
        PgService declining = service(1, 0, 0, "");
        assertThat(declining.approve(42, 1000)).isInstanceOf(Approval.Declined.class);
        assertThat(declining.findByOrder(42)).get().extracting(PgTransaction::status).isEqualTo("FAILED");
        assertThat(declining.approve(42, 1000)).isInstanceOf(Approval.Declined.class);
        assertThat(Files.exists(dir.resolve("pg-transactions-2026-12-18.csv"))).isFalse();
    }

    @Test
    void 타임아웃_비율이면_승인은_하고_응답만_늦춘다() {
        PgService pg = service(0, 1, 0, "");

        Approval.Approved result = (Approval.Approved) pg.approve(42, 1000);

        assertThat(result.respondAfter()).isEqualTo(Duration.ofSeconds(5));
        assertThat(pg.findByOrder(42)).get().extracting(PgTransaction::status).isEqualTo("APPROVED");
    }

    @Test
    void 취소는_멱등이고_CSV에는_한_번만_남는다() throws Exception {
        PgService pg = service(0, 0, 0, "");
        PgTransaction tx = ((Approval.Approved) pg.approve(42, 1000)).tx();

        PgTransaction first = pg.cancel(tx.pgTxId()).orElseThrow();
        PgTransaction second = pg.cancel(tx.pgTxId()).orElseThrow();

        assertThat(second.cancelTxId()).isEqualTo(first.cancelTxId());
        assertThat(csvLines()).hasSize(3).last().asString()
                .startsWith(tx.pgTxId() + ",CANCEL," + first.cancelTxId() + ",42,1000,0,");
        assertThat(pg.approve(42, 1000)).isInstanceOf(Approval.Duplicate.class);
    }

    @Test
    void 없는_거래는_취소할_수_없다() {
        assertThat(service(0, 0, 0, "").cancel("pg_none")).isEmpty();
    }

    @Test
    void 중복_웹훅_비율이면_같은_웹훅을_두_번_보낸다() throws Exception {
        AtomicInteger received = new AtomicInteger();
        CountDownLatch twice = new CountDownLatch(2);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            twice.countDown();
        });
        server.start();
        try {
            PgService pg = service(0, 0, 1, "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            pg.approve(42, 1000);
            assertThat(twice.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200);
            assertThat(received).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void CSV_파일명은_서울_날짜() {
        PgFileWriter writer = new PgFileWriter(new MockPgProperties(Duration.ZERO, Duration.ZERO, 0, Duration.ZERO, 0, 0,
                "", Duration.ZERO, BigDecimal.ZERO, dir));
        assertThat(writer.fileFor(LocalDateTime.of(2026, 12, 31, 23, 59)).getFileName())
                .hasToString("pg-transactions-2026-12-31.csv");
    }
}
