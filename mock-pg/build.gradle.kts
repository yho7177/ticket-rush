plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":domain-core"))

    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    runtimeOnly(libs.micrometer.registry.prometheus)

    testImplementation(libs.spring.boot.starter.webmvc.test)
}
