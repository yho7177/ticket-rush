package io.github.yho7177.ticketrush.settlement;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class SettlementBatchApplication {

    /**
     * 평소에는 웹 서버(health·prometheus)로 떠 있는다.
     * 작업을 한 번 돌리고 끝낼 때는 {@code --spring.main.web-application-type=none}으로 실행하고,
     * 작업 결과를 종료 코드로 돌려준다(실패하면 0이 아니다).
     */
    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(SettlementBatchApplication.class, args);
        if (!(context instanceof WebServerApplicationContext)) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
