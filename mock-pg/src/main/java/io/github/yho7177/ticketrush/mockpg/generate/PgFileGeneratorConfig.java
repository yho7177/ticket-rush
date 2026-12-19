package io.github.yho7177.ticketrush.mockpg.generate;

import io.github.yho7177.ticketrush.mockpg.MockPgProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class PgFileGeneratorConfig {

    /** 수수료율과 PG 파일 위치는 실시간 승인과 같은 값을 쓴다 */
    @Bean
    PgFileGenerator pgFileGenerator(PgFileGeneratorProperties generator, MockPgProperties pg) {
        return new PgFileGenerator(generator, pg.feeRate(), pg.filesDir());
    }
}
