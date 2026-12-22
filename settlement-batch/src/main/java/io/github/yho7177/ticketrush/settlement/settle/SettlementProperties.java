package io.github.yho7177.ticketrush.settlement.settle;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * nightlySettlementJob 정산 설정(7단계).
 *
 * @param chunkSize 정산 상세 Step의 청크 크기 = Reader 페이지 크기
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(int chunkSize) {
}
