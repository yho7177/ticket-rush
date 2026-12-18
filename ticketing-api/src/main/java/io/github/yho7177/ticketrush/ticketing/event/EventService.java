package io.github.yho7177.ticketrush.ticketing.event;

import java.util.List;
import java.util.Map;

import io.github.yho7177.ticketrush.ticketing.common.BusinessException;
import io.github.yho7177.ticketrush.ticketing.common.ErrorCode;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.CreateEventRequest;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventSummary;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.GradeDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.GradeRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventService {

    private final EventRepository eventRepository;
    private final TicketGradeRepository gradeRepository;
    private final OrganizerRepository organizerRepository;
    private final RedisStockRepository redisStock;

    public EventService(EventRepository eventRepository, TicketGradeRepository gradeRepository,
                        OrganizerRepository organizerRepository, RedisStockRepository redisStock) {
        this.eventRepository = eventRepository;
        this.gradeRepository = gradeRepository;
        this.organizerRepository = organizerRepository;
        this.redisStock = redisStock;
    }

    /**
     * 공연과 등급을 저장하고 Redis에 재고를 올린다.
     * Redis 적재를 트랜잭션 안에서 하므로 Redis가 실패하면 DB도 롤백된다.
     */
    @Transactional
    public EventDetail create(CreateEventRequest request) {
        if (!organizerRepository.existsById(request.organizerId())) {
            throw new BusinessException(ErrorCode.ORGANIZER_NOT_FOUND);
        }
        if (!request.saleStartsAt().isBefore(request.saleEndsAt())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        Event event = eventRepository.save(new Event(request.organizerId(), request.title(), request.venue(),
                request.startsAt(), request.saleStartsAt(), request.saleEndsAt()));

        List<TicketGrade> grades = request.grades().stream()
                .map((GradeRequest g) -> new TicketGrade(event.getId(), g.name(), g.price(), g.quantity()))
                .toList();
        gradeRepository.saveAllAndFlush(grades);
        grades.forEach(g -> redisStock.load(g.getId(), g.getTotalQuantity()));

        return toDetail(event, grades, Map.of());
    }

    @Transactional(readOnly = true)
    public List<EventSummary> list() {
        return eventRepository.findAll().stream().map(EventSummary::from).toList();
    }

    @Transactional(readOnly = true)
    public EventDetail detail(long eventId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new BusinessException(ErrorCode.EVENT_NOT_FOUND));
        List<TicketGrade> grades = gradeRepository.findByEventIdOrderByIdAsc(eventId);
        Map<Long, Integer> remaining = redisStock.remaining(grades.stream().map(TicketGrade::getId).toList());
        return toDetail(event, grades, remaining);
    }

    /** 남은 수량은 Redis 값을 쓰고, 키가 없으면 DB 값을 쓴다. */
    private static EventDetail toDetail(Event e, List<TicketGrade> grades, Map<Long, Integer> redisRemaining) {
        List<GradeDetail> gradeDetails = grades.stream()
                .map(g -> new GradeDetail(g.getId(), g.getName(), g.getPrice(), g.getTotalQuantity(),
                        redisRemaining.getOrDefault(g.getId(), g.getRemainingQuantity())))
                .toList();
        return new EventDetail(e.getId(), e.getOrganizerId(), e.getTitle(), e.getVenue(), e.getStartsAt(),
                e.getSaleStartsAt(), e.getSaleEndsAt(), e.getStatus(), gradeDetails);
    }
}
