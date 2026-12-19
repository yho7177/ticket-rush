package io.github.yho7177.ticketrush.settlement.generate;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 데이터 생성 규모. 날짜·시드·예매 건수는 JobParameter로 받고, 나머지는 설정값이다.
 *
 * @param organizers 기획사 수
 * @param events     공연 수 (공연마다 등급 3개)
 * @param members    회원 수
 * @param chunkSize  청크 크기 = 한 번에 보내는 다중 INSERT 행 수
 * @param exportDir  승인 결제 CSV를 남길 디렉터리 (mock-pg가 읽는다)
 */
@ConfigurationProperties("generation")
public record GenerationProperties(
        int organizers,
        int events,
        int members,
        int chunkSize,
        Path exportDir) {
}
