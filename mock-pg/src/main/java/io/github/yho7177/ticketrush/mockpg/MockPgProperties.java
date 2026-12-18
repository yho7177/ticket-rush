package io.github.yho7177.ticketrush.mockpg;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 실제 PG처럼 늦고, 끊기고, 웹훅을 두 번 보내게 하는 설정.
 *
 * @param delayMin             승인 처리 최소 지연
 * @param delayMax             승인 처리 최대 지연 (최소~최대 사이 균등 분포)
 * @param timeoutRate          승인은 했지만 응답을 timeoutDelay만큼 늦게 주는 비율 (가맹점 입장에선 타임아웃)
 * @param timeoutDelay         위 경우의 응답 지연
 * @param failureRate          승인 거절 비율 (거래는 남지 않는다)
 * @param duplicateWebhookRate 같은 웹훅을 두 번 보내는 비율
 * @param webhookUrl           승인 웹훅을 보낼 주소. 비어 있으면 보내지 않는다
 * @param webhookDelay         승인 후 웹훅을 보내기까지의 지연
 * @param feeRate              PG 수수료율 (승인 금액 × 율, 원 미만 버림)
 * @param filesDir             날짜별 거래 CSV를 남길 디렉터리
 */
@ConfigurationProperties("mockpg")
public record MockPgProperties(
        Duration delayMin,
        Duration delayMax,
        double timeoutRate,
        Duration timeoutDelay,
        double failureRate,
        double duplicateWebhookRate,
        String webhookUrl,
        Duration webhookDelay,
        BigDecimal feeRate,
        Path filesDir) {
}
