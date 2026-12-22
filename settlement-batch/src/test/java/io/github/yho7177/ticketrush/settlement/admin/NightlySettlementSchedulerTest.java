package io.github.yho7177.ticketrush.settlement.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.SimpleTriggerContext;

class NightlySettlementSchedulerTest {

    final SettlementJobService jobs = mock(SettlementJobService.class);
    final NightlySettlementScheduler scheduler = new NightlySettlementScheduler(jobs);

    @Test
    void 서울_새벽_2시에_돈다() {
        CronTrigger trigger = new CronTrigger(cron("application.yml"), ZoneId.of(NightlySettlementScheduler.ZONE));
        Instant last = Instant.parse("2026-12-22T17:00:00Z");   // 서울 12-23 02:00
        assertThat(trigger.nextExecution(new SimpleTriggerContext(last, last, last)))
                .isEqualTo(Instant.parse("2026-12-23T17:00:00Z"));
    }

    @Test
    void 명령줄_작업_프로세스에서는_돌지_않는다() {
        assertThat(cron("application-nightly.yml")).isEqualTo("-");
        assertThat(cron("application-generate.yml")).isEqualTo("-");
    }

    @Test
    void 서울_날짜로_전날을_정산한다() {
        scheduler.launchFor(Instant.parse("2026-12-22T17:00:00Z"));   // UTC로는 아직 22일이다

        verify(jobs).launch(LocalDate.of(2026, 12, 22));
    }

    @Test
    void 이미_끝났거나_실행_중이면_건너뛴다() {
        LocalDate date = LocalDate.of(2026, 12, 22);
        when(jobs.launch(any())).thenThrow(new SettlementJobService.AlreadyCompletedException(date))
                .thenThrow(new SettlementJobService.AlreadyRunningException(date));

        assertThatCode(() -> scheduler.launchFor(Instant.parse("2026-12-22T17:00:00Z"))).doesNotThrowAnyException();
        assertThatCode(() -> scheduler.launchFor(Instant.parse("2026-12-22T17:00:00Z"))).doesNotThrowAnyException();
    }

    static String cron(String file) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        return yaml.getObject().getProperty("settlement.cron");
    }
}
