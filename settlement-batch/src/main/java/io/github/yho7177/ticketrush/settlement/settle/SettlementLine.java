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
     * @throws SettlementDataException 금액·수수료율이 범위를 벗어났거나 수수료 합이 결제금액보다 크면(데이터 오류)
     */
    static SettlementLine sale(SaleRow row, LocalDate settleDate) {
        long platformFee;
        long net;
        try {
            platformFee = FeeCalculator.platformFee(row.amount(), row.feeRate());
            net = FeeCalculator.payout(row.amount(), row.feeRate(), row.pgFee());
        } catch (IllegalArgumentException e) {
            throw new SettlementDataException(row.pgTxId(), e.getMessage());
        }
        return new SettlementLine(settleDate, row.pgTxId(), row.organizerId(), row.paymentId(),
                SettlementLineType.SALE, row.amount(), platformFee, row.pgFee(), net);
    }

    /**
     * 환불 줄. 수수료율을 다시 읽지 않고 SALE 줄의 부호만 바꾼다(ADR 0026).
     *
     * @throws SettlementDataException 환불·취소 금액이 판매 금액과 다르면(데이터 오류). 부분 환불은 없다
     */
    static SettlementLine refund(RefundRow row, LocalDate settleDate) {
        if (row.refundAmount() != row.saleGross() || row.cancelAmount() != row.saleGross()) {
            throw new SettlementDataException(row.pgTxId(), "환불 금액이 판매 금액과 다릅니다: 판매 %d, 환불 %d, PG 취소 %d".formatted(
                    row.saleGross(), row.refundAmount(), row.cancelAmount()));
        }
        return new SettlementLine(settleDate, row.pgTxId(), row.organizerId(), row.paymentId(),
                SettlementLineType.REFUND, -row.saleGross(), -row.salePlatformFee(), -row.salePgFee(), -row.saleNet());
    }
}
