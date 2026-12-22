package io.github.yho7177.ticketrush.settlement.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 매일 새벽 전날을 정산한다. 이미 끝났거나 실행 중인 날짜는 건너뛴다.
 * 실패한 날짜를 스스로 다시 돌리지는 않는다. 원인을 고친 뒤 관리자 API로 재시작한다(ADR 0032).
 */
@Component
public class NightlySettlementScheduler {

    /** 정산 날짜의 기준. 컨테이너 시계는 UTC라 직접 정한다 */
    static final String ZONE = "Asia/Seoul";

    private static final Logger log = LoggerFactory.getLogger(NightlySettlementScheduler.class);

    private final SettlementJobService jobs;

    public NightlySettlementScheduler(SettlementJobService jobs) {
        this.jobs = jobs;
    }

    @Scheduled(cron = "${settlement.cron}", zone = ZONE)
    void run() {
        launchFor(Instant.now());
    }

    void launchFor(Instant now) {
        LocalDate date = now.atZone(ZoneId.of(ZONE)).toLocalDate().minusDays(1);
        try {
            boolean restart = jobs.launch(date);
            log.info("[야간 정산] targetDate={} {}", date, restart ? "재시작" : "시작");
        } catch (SettlementJobService.AlreadyRunningException | SettlementJobService.AlreadyCompletedException e) {
            log.warn("[야간 정산] targetDate={} 건너뜀: {}", date, e.getMessage());
        }
    }
}
