package io.github.yho7177.ticketrush.settlement.settle;

/**
 * 거래 하나의 데이터가 틀려 정산할 수 없다. 이 거래만 건너뛴다(ADR 0031).
 */
public class SettlementDataException extends RuntimeException {

    private final String pgTxId;

    public SettlementDataException(String pgTxId, String message) {
        super(message);
        this.pgTxId = pgTxId;
    }

    public String pgTxId() {
        return pgTxId;
    }
}
