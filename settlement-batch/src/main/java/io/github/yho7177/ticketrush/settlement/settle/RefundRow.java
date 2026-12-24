package io.github.yho7177.ticketrush.settlement.settle;

/**
 * 차감할 환불 한 건: PG 취소 줄 + 우리 취소 기록 + 뒤집을 SALE 줄의 금액.
 *
 * @param refundAmount 우리 refund 금액. 자동 취소라 refund가 없으면 결제 금액
 * @param cancelAmount PG 취소 금액
 */
public record RefundRow(String pgTxId, long paymentId, long organizerId, long refundAmount, long cancelAmount,
                        long saleGross, long salePlatformFee, long salePgFee, long saleNet) {
}
