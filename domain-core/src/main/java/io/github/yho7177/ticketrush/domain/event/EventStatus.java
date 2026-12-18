package io.github.yho7177.ticketrush.domain.event;

/**
 * 공연 상태 (event.status). 판매 가능 여부는 상태와 판매 기간을 함께 본다.
 */
public enum EventStatus {
    OPEN,
    CLOSED
}
