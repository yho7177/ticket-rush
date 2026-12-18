package io.github.yho7177.ticketrush.ticketing.event;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "ticket_grade")
public class TicketGrade {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long eventId;

    private String name;

    private long price;

    private int totalQuantity;

    private int remainingQuantity;

    /** 낙관적 락 전략이 쓴다. 다른 전략에서도 엔티티로 고치면 함께 올라간다. */
    @Version
    private Long version;

    protected TicketGrade() {
    }

    public TicketGrade(Long eventId, String name, long price, int quantity) {
        this.eventId = eventId;
        this.name = name;
        this.price = price;
        this.totalQuantity = quantity;
        this.remainingQuantity = quantity;
    }

    public boolean hasStock(int quantity) {
        return remainingQuantity >= quantity;
    }

    /** 호출 전에 hasStock으로 확인한다. 그래도 음수가 되면 DB CHECK가 막는다. */
    public void decrease(int quantity) {
        this.remainingQuantity -= quantity;
    }

    public Long getId() { return id; }
    public Long getEventId() { return eventId; }
    public String getName() { return name; }
    public long getPrice() { return price; }
    public int getTotalQuantity() { return totalQuantity; }
    public int getRemainingQuantity() { return remainingQuantity; }
}
