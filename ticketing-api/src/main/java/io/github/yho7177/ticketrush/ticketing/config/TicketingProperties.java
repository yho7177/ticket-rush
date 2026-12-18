package io.github.yho7177.ticketrush.ticketing.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing")
public record TicketingProperties(Reservation reservation, Stock stock, Pg pg, Payment payment, Jobs jobs) {

    public record Reservation(int maxQuantityPerMember, Duration paymentTimeout) {
    }

    /**
     * @param strategy pessimistic | optimistic | conditional | redisson | redis-lua
     */
    public record Stock(String strategy, Optimistic optimistic, Redisson redisson) {
    }

    public record Optimistic(int maxRetries, Duration backoff) {
    }

    public record Redisson(Duration waitTime, Duration leaseTime) {
    }

    /** PG(mock-pg) 연결. readTimeout을 넘기면 실패로 단정하지 않고 조회로 확인한다. */
    public record Pg(String baseUrl, Duration connectTimeout, Duration readTimeout) {
    }

    /**
     * @param recoverAfter READY로 이만큼 남은 결제는 PG 조회로 확정한다
     * @param giveUpAfter  PG에도 거래가 없는 READY가 이만큼 지나면 실패로 본다
     */
    public record Payment(Duration recoverAfter, Duration giveUpAfter) {
    }

    /** 스케줄 작업 한 번에 처리할 최대 건수 */
    public record Jobs(int batchSize) {
    }
}
