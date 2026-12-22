package io.github.yho7177.ticketrush.settlement.settle;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * nightlySettlementJob 정산 설정(7단계).
 *
 * @param chunkSize 정산 상세 Step의 청크 크기 = Reader 페이지 크기
 * @param gridSize  정산 상세 Step의 파티션 수(p0~p{n-1}). 재시작한 Job은 처음 실행의 값을 그대로 쓴다
 * @param skipLimit 하루 정산에서 건너뛸 수 있는 거래 수. 넘으면 Job이 실패한다
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(int chunkSize, int gridSize, int skipLimit) {
}
