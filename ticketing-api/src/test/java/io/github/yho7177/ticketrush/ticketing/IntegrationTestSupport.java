package io.github.yho7177.ticketrush.ticketing;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * MySQL·Redis 컨테이너를 테스트 JVM 전체에서 한 번만 띄우고, 모든 통합 테스트가 같은 Spring 컨텍스트를 쓴다.
 * Docker가 없으면 건너뛴다.
 */
@SpringBootTest(properties = "ticketing.scheduling.enabled=false")
@Testcontainers(disabledWithoutDocker = true)
public abstract class IntegrationTestSupport {

    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    static {
        MYSQL.start();
        REDIS.start();
    }
}
