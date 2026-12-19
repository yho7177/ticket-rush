package io.github.yho7177.ticketrush.settlement.generate;

import java.time.LocalDate;

/**
 * 실행 중인 dataGenerationJob의 {@link GenerationPlan}. {@code @JobScope} 빈으로 만들어 JobParameter를 읽는다.
 * (GenerationPlan은 record(final)라 스코프 프록시를 만들 수 없어 한 겹 감쌌다.)
 */
public class JobPlan {

    private final GenerationPlan plan;

    public JobPlan(String date, String seed, String count, GenerationProperties sizes) {
        this.plan = GenerationPlan.of(LocalDate.parse(date), Long.parseLong(seed), Long.parseLong(count), sizes);
    }

    public GenerationPlan get() {
        return plan;
    }
}
