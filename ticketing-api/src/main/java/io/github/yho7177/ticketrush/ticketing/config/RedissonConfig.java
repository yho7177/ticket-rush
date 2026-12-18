package io.github.yho7177.ticketrush.ticketing.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson 스타터 대신 코어 클라이언트를 직접 만든다. 접속 정보는 Spring Data Redis와 같은 곳
 * (spring.data.redis.* 또는 Testcontainers @ServiceConnection)에서 가져온다.
 */
@Configuration
class RedissonConfig {

    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient(DataRedisConnectionDetails details) {
        DataRedisConnectionDetails.Standalone standalone = details.getStandalone();
        Config config = new Config();
        config.useSingleServer()
                .setAddress("redis://" + standalone.getHost() + ":" + standalone.getPort())
                .setDatabase(standalone.getDatabase());
        // Redisson 4부터 인증 정보는 Config 수준에 둔다
        if (details.getPassword() != null) {
            config.setPassword(details.getPassword());
        }
        if (details.getUsername() != null) {
            config.setUsername(details.getUsername());
        }
        return Redisson.create(config);
    }
}
