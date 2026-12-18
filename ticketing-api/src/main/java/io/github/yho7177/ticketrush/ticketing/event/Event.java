package io.github.yho7177.ticketrush.ticketing.event;

import java.time.LocalDateTime;

import io.github.yho7177.ticketrush.domain.event.EventStatus;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "event")
public class Event {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long organizerId;

    private String title;

    private String venue;

    private LocalDateTime startsAt;

    private LocalDateTime saleStartsAt;

    private LocalDateTime saleEndsAt;

    // Hibernate는 MySQL에서 enum을 네이티브 ENUM으로 매핑한다. 스키마는 VARCHAR이므로 고정한다.
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    private EventStatus status;

    protected Event() {
    }

    public Event(Long organizerId, String title, String venue, LocalDateTime startsAt,
                 LocalDateTime saleStartsAt, LocalDateTime saleEndsAt) {
        this.organizerId = organizerId;
        this.title = title;
        this.venue = venue;
        this.startsAt = startsAt;
        this.saleStartsAt = saleStartsAt;
        this.saleEndsAt = saleEndsAt;
        this.status = EventStatus.OPEN;
    }

    /** 판매 기간은 [saleStartsAt, saleEndsAt). */
    public boolean isOnSale(LocalDateTime now) {
        return status == EventStatus.OPEN && !now.isBefore(saleStartsAt) && now.isBefore(saleEndsAt);
    }

    public Long getId() { return id; }
    public Long getOrganizerId() { return organizerId; }
    public String getTitle() { return title; }
    public String getVenue() { return venue; }
    public LocalDateTime getStartsAt() { return startsAt; }
    public LocalDateTime getSaleStartsAt() { return saleStartsAt; }
    public LocalDateTime getSaleEndsAt() { return saleEndsAt; }
    public EventStatus getStatus() { return status; }
}
