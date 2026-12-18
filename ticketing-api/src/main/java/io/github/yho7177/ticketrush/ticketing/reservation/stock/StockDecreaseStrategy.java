package io.github.yho7177.ticketrush.ticketing.reservation.stock;

import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDraft;

/**
 * 재고 차감 전략. 재고를 줄이고 예매를 저장해 예매 id를 돌려준다.
 * 매진이면 SOLD_OUT, 이미 예매했으면 DuplicateReservationException을 던진다.
 * ticketing.stock.strategy 설정으로 하나를 고른다.
 */
public interface StockDecreaseStrategy {

    String name();

    long reserve(ReservationDraft draft);
}
