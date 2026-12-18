package io.github.yho7177.ticketrush.ticketing.event;

import java.net.URI;
import java.util.List;

import io.github.yho7177.ticketrush.ticketing.event.EventDtos.CreateEventRequest;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventDetail;
import io.github.yho7177.ticketrush.ticketing.event.EventDtos.EventSummary;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EventController {

    private final EventService eventService;

    public EventController(EventService eventService) {
        this.eventService = eventService;
    }

    @PostMapping("/api/admin/events")
    public ResponseEntity<EventDetail> create(@Valid @RequestBody CreateEventRequest request) {
        EventDetail created = eventService.create(request);
        return ResponseEntity.created(URI.create("/api/events/" + created.id())).body(created);
    }

    @GetMapping("/api/events")
    public List<EventSummary> list() {
        return eventService.list();
    }

    @GetMapping("/api/events/{eventId}")
    public EventDetail detail(@PathVariable long eventId) {
        return eventService.detail(eventId);
    }
}
