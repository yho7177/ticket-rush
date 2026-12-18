package io.github.yho7177.ticketrush.ticketing.reservation;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.reservation.ReservationDtos.ReservationResult;

/** n개 작업을 가상 스레드에 올리고, 모두 준비되면 CountDownLatch로 동시에 출발시킨다. */
final class Race {

    interface Call {
        ReservationResult run(int index) throws Exception;
    }

    /**
     * @param created  새로 만든 예매 수
     * @param replayed 같은 Idempotency-Key의 처음 결과를 돌려받은 수
     * @param failures 에러 코드(또는 예외) → 횟수
     */
    record Outcome(int created, int replayed, Map<String, Integer> failures, long elapsedMillis) {
    }

    private Race() {
    }

    static Outcome run(int n, Call call) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger replayed = new AtomicInteger();
        Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
        long begin;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                int index = i;
                executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        ReservationResult result = call.run(index);
                        (result.replayed() ? replayed : created).incrementAndGet();
                    } catch (BusinessException e) {
                        failures.computeIfAbsent(e.errorCode().name(), k -> new AtomicInteger()).incrementAndGet();
                    } catch (Exception e) {
                        failures.computeIfAbsent(e.getClass().getSimpleName() + ": " + e.getMessage(),
                                k -> new AtomicInteger()).incrementAndGet();
                    }
                });
            }
            ready.await();
            begin = System.nanoTime();
            start.countDown();
        }
        long elapsed = (System.nanoTime() - begin) / 1_000_000;
        Map<String, Integer> counts = new ConcurrentHashMap<>();
        failures.forEach((k, v) -> counts.put(k, v.get()));
        return new Outcome(created.get(), replayed.get(), counts, elapsed);
    }
}
