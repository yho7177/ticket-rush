package io.github.yho7177.ticketrush.ticketing.event;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<Event, Long> {

    /** 판매가 끝난 공연(재고 정합성 검사 대상) */
    List<Event> findBySaleEndsAtBetween(LocalDateTime from, LocalDateTime to);
}
