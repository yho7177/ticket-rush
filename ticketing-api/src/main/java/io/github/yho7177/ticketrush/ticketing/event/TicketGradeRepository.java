package io.github.yho7177.ticketrush.ticketing.event;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketGradeRepository extends JpaRepository<TicketGrade, Long> {

    List<TicketGrade> findByEventIdOrderByIdAsc(Long eventId);

    /** 비관적 락: SELECT ... FOR UPDATE */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from TicketGrade g where g.id = :id")
    Optional<TicketGrade> findByIdForUpdate(@Param("id") Long id);

    /** 조건부 UPDATE: 재고가 모자라면 0행. version은 건드리지 않는다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TicketGrade g set g.remainingQuantity = g.remainingQuantity - :quantity "
            + "where g.id = :id and g.remainingQuantity >= :quantity")
    int decreaseIfEnough(@Param("id") Long id, @Param("quantity") int quantity);

    /**
     * 만료·취소·환불로 재고를 돌려놓는다. version도 올려야 한다. 낙관적 락·Redisson 전략은 읽은 재고에서 뺀 값을
     * 그대로 저장하므로, 그 사이 돌아온 재고를 version 충돌로 알아채지 못하면 덮어써서 잃는다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update TicketGrade g set g.remainingQuantity = g.remainingQuantity + :quantity, g.version = g.version + 1 "
            + "where g.id = :id")
    int increase(@Param("id") Long id, @Param("quantity") int quantity);
}
