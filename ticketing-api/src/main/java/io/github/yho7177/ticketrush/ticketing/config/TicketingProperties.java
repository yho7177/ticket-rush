package io.github.yho7177.ticketrush.ticketing.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing")
public record TicketingProperties(Reservation reservation, Stock stock) {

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
}
