package io.github.yho7177.ticketrush.mockpg;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 승인 웹훅을 비동기로 보낸다. 일정 비율로 같은 웹훅을 한 번 더 보낸다(실제 PG의 재전송 흉내). */
@Component
public class WebhookSender {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);

    private final MockPgProperties properties;
    private final RestClient client;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public WebhookSender(MockPgProperties properties) {
        this.properties = properties;
        // Boot 4는 RestClient.Builder 자동 설정이 별도 모듈이라 직접 만든다
        this.client = RestClient.create();
    }

    public void approved(PgTransaction tx) {
        String url = properties.webhookUrl();
        if (url == null || url.isBlank()) {
            return;
        }
        Map<String, Object> body = Map.of(
                "type", "PAYMENT_APPROVED",
                "orderId", tx.orderId(),
                "pgTxId", tx.pgTxId(),
                "amount", tx.amount(),
                "approvedAt", tx.approvedAt().toString());
        int times = ThreadLocalRandom.current().nextDouble() < properties.duplicateWebhookRate() ? 2 : 1;
        executor.submit(() -> {
            for (int i = 0; i < times; i++) {
                sleep(i == 0 ? properties.webhookDelay() : Duration.ofMillis(50));
                try {
                    client.post().uri(url).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
                } catch (RuntimeException e) {
                    // 실제 PG도 재시도 횟수가 정해져 있다. 놓친 웹훅은 가맹점의 조회와 다음 날 대사가 메운다
                    log.warn("웹훅 전송 실패 orderId={} ({}/{}): {}", tx.orderId(), i + 1, times, e.getMessage());
                }
            }
        });
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
