package io.github.yho7177.ticketrush.ticketing.config;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ClockConfig {

    /** DB(+09:00), JDBC(serverTimezone=Asia/Seoul)와 같은 시간대로 LocalDateTime을 만든다. */
    @Bean
    Clock clock() {
        return Clock.system(ZoneId.of("Asia/Seoul"));
    }
}
