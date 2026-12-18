plugins {
    alias(libs.plugins.spring.boot) apply false
}

allprojects {
    group = "io.github.yho7177.ticketrush"
    version = "0.0.1-SNAPSHOT"
}

subprojects {
    apply(plugin = "java")

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    // Boot BOM이 모든 모듈의 라이브러리 버전을 맞춘다 (domain-core 포함)
    dependencies {
        "implementation"(platform(rootProject.libs.spring.boot.dependencies))
        "testImplementation"(platform(rootProject.libs.testcontainers.bom))
        "testRuntimeOnly"(rootProject.libs.junit.platform.launcher)
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-parameters")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
