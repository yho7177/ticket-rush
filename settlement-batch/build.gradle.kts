plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":domain-core"))

    implementation(libs.spring.boot.starter.batch.jdbc)
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.mysql)
    runtimeOnly(libs.micrometer.registry.prometheus)
    runtimeOnly(libs.mysql.connector.j)

    testImplementation(libs.spring.boot.starter.batch.jdbc.test)
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mysql)
}

// 정산 테스트가 검산 SQL을 직접 돌린다. 파일이 바뀌면 테스트도 다시 돈다
tasks.test {
    inputs.files(rootProject.file("data-gen/settlement-check.sql"), rootProject.file("data-gen/carryover-check.sql"))
}
