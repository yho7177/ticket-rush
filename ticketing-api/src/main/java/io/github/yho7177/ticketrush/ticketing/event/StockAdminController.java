package io.github.yho7177.ticketrush.ticketing.event;

import java.util.List;

import io.github.yho7177.ticketrush.ticketing.event.StockAdminService.GradeStock;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 재고 검사·재동기화(관리자). 로컬 실행만 전제로 해서 인증은 두지 않는다. */
@RestController
public class StockAdminController {

    private final StockAdminService service;

    public StockAdminController(StockAdminService service) {
        this.service = service;
    }

    @GetMapping("/api/admin/events/{eventId}/stock")
    List<GradeStock> check(@PathVariable long eventId) {
        return service.check(eventId);
    }

    @PostMapping("/api/admin/events/{eventId}/stock/resync")
    List<GradeStock> resync(@PathVariable long eventId) {
        return service.resync(eventId);
    }
}
