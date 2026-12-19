package io.github.yho7177.ticketrush.mockpg.generate;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * PG 거래 파일 생성기 설정(5단계). 불일치 비율은 그날 우리 쪽 승인 결제 건수에 대한 비율이다.
 *
 * @param exportsDir          settlement-batch가 남긴 승인 결제 CSV 디렉터리
 * @param amountMismatchRate  PG 금액이 우리와 다른 거래
 * @param missingInPgRate     우리에게는 있는데 PG 파일에 없는 거래
 * @param missingInOursRate   PG 파일에만 있는 거래(우리 쪽에 없는 주문 번호)
 * @param statusMismatchRate  상태가 다른 거래(우리 승인 · PG 취소, 또는 우리 환불 · PG 승인 그대로)
 */
@ConfigurationProperties("mockpg.generator")
public record PgFileGeneratorProperties(
        Path exportsDir,
        double amountMismatchRate,
        double missingInPgRate,
        double missingInOursRate,
        double statusMismatchRate) {

    public PgFileGeneratorProperties {
        if (amountMismatchRate + missingInPgRate + statusMismatchRate >= 1) {
            throw new IllegalArgumentException("불일치 비율의 합은 1보다 작아야 합니다");
        }
    }
}
