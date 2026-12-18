package io.github.yho7177.ticketrush.ticketing.event;

import java.time.LocalDateTime;
import java.util.List;

import io.github.yho7177.ticketrush.domain.event.EventStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public final class EventDtos {

    private EventDtos() {
    }

    public record CreateEventRequest(
            @NotNull Long organizerId,
            @NotBlank String title,
            @NotBlank String venue,
            @NotNull LocalDateTime startsAt,
            @NotNull LocalDateTime saleStartsAt,
            @NotNull LocalDateTime saleEndsAt,
            @NotEmpty List<@Valid GradeRequest> grades) {
    }

    public record GradeRequest(@NotBlank String name, @PositiveOrZero long price, @Min(1) int quantity) {
    }

    public record EventSummary(Long id, String title, String venue, LocalDateTime startsAt,
                               LocalDateTime saleStartsAt, LocalDateTime saleEndsAt, EventStatus status) {

        static EventSummary from(Event e) {
            return new EventSummary(e.getId(), e.getTitle(), e.getVenue(), e.getStartsAt(),
                    e.getSaleStartsAt(), e.getSaleEndsAt(), e.getStatus());
        }
    }

    public record EventDetail(Long id, Long organizerId, String title, String venue, LocalDateTime startsAt,
                              LocalDateTime saleStartsAt, LocalDateTime saleEndsAt, EventStatus status,
                              List<GradeDetail> grades) {
    }

    /** remainingQuantity는 Redis 값이다. */
    public record GradeDetail(Long id, String name, long price, int totalQuantity, int remainingQuantity) {
    }
}
