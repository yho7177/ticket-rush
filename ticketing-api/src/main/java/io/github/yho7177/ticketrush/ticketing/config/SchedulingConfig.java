package io.github.yho7177.ticketrush.ticketing.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 만료·결제 복구·재고 검사 스케줄. ticketing.scheduling.enabled=false면 끈다(테스트). */
@Configuration
@EnableScheduling
@ConditionalOnBooleanProperty(name = "ticketing.scheduling.enabled", matchIfMissing = true)
class SchedulingConfig {
}
