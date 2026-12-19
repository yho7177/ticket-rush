package io.github.yho7177.ticketrush.settlement.generate;

import java.util.function.LongFunction;
import java.util.function.LongSupplier;

import org.springframework.batch.infrastructure.item.support.AbstractItemCountingItemStreamItemReader;

/**
 * id 1, 2, … total을 차례로 읽어 행으로 바꾼다. DB를 읽지 않는 "생성기" Reader다.
 * <p>
 * 읽은 개수를 ExecutionContext에 남기므로(부모 클래스), 실패한 Step을 재시작하면 마지막 커밋 다음 id부터 이어 간다.
 * 행은 id만으로 계산되므로({@link GenerationPlan}) 이어서 만든 값도 처음부터 만든 값과 같다.
 */
public class SequenceReader<T> extends AbstractItemCountingItemStreamItemReader<T> {

    private final LongSupplier total;
    private final LongFunction<T> row;
    private long last;

    /**
     * @param total 작업이 시작될 때 읽는다(JobParameter의 건수가 그때 정해지므로)
     */
    public SequenceReader(String name, LongSupplier total, LongFunction<T> row) {
        this.total = total;
        this.row = row;
        setName(name);
    }

    @Override
    protected void doOpen() {
        last = total.getAsLong();
        if (last > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("한 Step에서 만들 수 있는 행은 " + Integer.MAX_VALUE + "개까지입니다");
        }
        setMaxItemCount((int) last);
    }

    @Override
    protected T doRead() {
        // 부모가 doRead 전에 currentItemCount를 1 늘린다 → 1부터 시작
        return row.apply(getCurrentItemCount());
    }

    @Override
    protected void jumpToItem(int itemIndex) {
        // 건너뛸 때 앞 행을 계산할 필요가 없다. 부모가 currentItemCount를 맞춘다
    }

    @Override
    protected void doClose() {
    }
}
