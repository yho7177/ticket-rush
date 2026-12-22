package io.github.yho7177.ticketrush.settlement.settle;

import java.math.BigDecimal;

/**
 * 정산할 판매 한 건: 대사 결과 MATCHED + 우리 결제 금액 + PG 파일의 수수료 + 기획사 수수료율(정산 시점).
 */
public record SaleRow(String pgTxId, long paymentId, long organizerId, long amount, BigDecimal feeRate, long pgFee) {
}
