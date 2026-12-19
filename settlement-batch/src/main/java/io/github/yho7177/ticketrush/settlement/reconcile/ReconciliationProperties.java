package io.github.yho7177.ticketrush.settlement.reconcile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * nightlySettlementJob 대사 설정(6단계).
 *
 * @param pgFilesDir        PG 거래 파일 디렉터리 (mock-pg가 쓰고 배치는 읽기만 한다)
 * @param chunkSize         적재·대사 청크 크기
 * @param gridSize          pgSideReconcileStep 파티션 수
 * @param mismatchThreshold 이 비율을 넘으면 정산으로 가지 않고 Job을 멈춘다. 0.01 = 1%
 */
@ConfigurationProperties("reconciliation")
public record ReconciliationProperties(
        Path pgFilesDir,
        int chunkSize,
        int gridSize,
        BigDecimal mismatchThreshold) {

    public Path pgFile(LocalDate date) {
        return pgFilesDir.resolve("pg-transactions-" + date + ".csv");
    }
}
