package io.github.yho7177.ticketrush.ticketing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TicketingApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(TicketingApiApplication.class, args);
    }
}
