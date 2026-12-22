package io.github.yho7177.ticketrush.settlement.settle;

import java.time.LocalDate;

import io.github.yho7177.ticketrush.domain.settlement.FeeCalculator;
import io.github.yho7177.ticketrush.domain.settlement.SettlementLineType;

/**
 * settlement_detail 한 줄. net = gross − platformFee − pgFee.
 */
public record SettlementLine(LocalDate settleDate, String pgTxId, long organizerId, long paymentId,
                             SettlementLineType type, long gross, long platformFee, long pgFee, long net) {

    /**
     * 판매 줄. PG 수수료는 다시 계산하지 않고 PG 파일 값을 쓴다(ADR 0021).
     *
     * @throws IllegalArgumentException 금액·수수료율이 범위를 벗어났거나 수수료 합이 결제금액보다 크면(데이터 오류)
     */
    static SettlementLine sale(SaleRow row, LocalDate settleDate) {
        long platformFee = FeeCalculator.platformFee(row.amount(), row.feeRate());
        long net = FeeCalculator.payout(row.amount(), row.feeRate(), row.pgFee());
        return new SettlementLine(settleDate, row.pgTxId(), row.organizerId(), row.paymentId(),
                SettlementLineType.SALE, row.amount(), platformFee, row.pgFee(), net);
    }
}
