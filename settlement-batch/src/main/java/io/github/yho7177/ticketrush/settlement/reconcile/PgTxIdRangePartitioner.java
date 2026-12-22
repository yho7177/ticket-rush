package io.github.yho7177.ticketrush.settlement.reconcile;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.partition.Partitioner;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 하루치 거래를 거래 번호(pg_tx_id) 순으로 gridSize등분한다. 파티션 i는 [from, to) 구간을 맡는다
 * (첫 구간은 from 없음, 마지막 구간은 to 없음). 결과 테이블의 PK가 거래 번호 순이라 파티션마다 서로 다른 구간에 쓴다.
 *
 * @param source     {@code 테이블 WHERE 조건}. 자리표시자는 날짜 하나이고, 거래 번호 순 인덱스로 읽을 수 있어야 한다
 * @param namePrefix 파티션 이름 앞부분. 재시작 때 이름이 같으면 Spring Batch가 지난 실행의 구간과 읽은 위치를 돌려준다
 */
public record PgTxIdRangePartitioner(JdbcTemplate jdbc, String source, LocalDate date, String namePrefix)
        implements Partitioner {

    public static final String FROM = "fromPgTxId";
    public static final String TO = "toPgTxId";

    private static final Logger log = LoggerFactory.getLogger(PgTxIdRangePartitioner.class);

    @Override
    public Map<String, ExecutionContext> partition(int gridSize) {
        long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + source, Long.class, date);
        // 경계 = i × count / gridSize 번째 거래 번호. 인덱스만 훑는다
        String[] bounds = new String[gridSize + 1];
        for (int i = 1; i < gridSize; i++) {
            List<String> found = jdbc.queryForList(
                    "SELECT pg_tx_id FROM " + source + " ORDER BY pg_tx_id LIMIT 1 OFFSET ?",
                    String.class, date, i * count / gridSize);
            bounds[i] = found.isEmpty() ? null : found.getFirst();
        }
        Map<String, ExecutionContext> partitions = new HashMap<>();
        for (int i = 0; i < gridSize; i++) {
            ExecutionContext context = new ExecutionContext();
            if (bounds[i] != null) {
                context.putString(FROM, bounds[i]);
            }
            if (bounds[i + 1] != null) {
                context.putString(TO, bounds[i + 1]);
            }
            partitions.put(namePrefix + "p" + i, context);
        }
        log.info("파티션 {}개({}p*), {}건, 경계 {}", gridSize, namePrefix, count, Arrays.toString(bounds));
        return partitions;
    }
}
