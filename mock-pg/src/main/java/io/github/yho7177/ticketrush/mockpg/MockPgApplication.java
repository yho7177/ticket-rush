package io.github.yho7177.ticketrush.mockpg;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MockPgApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockPgApplication.class, args);
    }

    /** 거래 시각과 CSV 날짜는 서울 기준 */
    @Bean
    Clock clock() {
        return Clock.system(ZoneId.of("Asia/Seoul"));
    }
}
