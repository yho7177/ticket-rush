# syntax=docker/dockerfile:1
# 앱 3개 공용 이미지. 사용: docker build --build-arg MODULE=ticketing-api .
ARG MODULE

FROM eclipse-temurin:25-jdk-noble AS build
ARG MODULE
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
# settings.gradle.kts가 모듈 4개를 모두 include하므로 전부 복사한다
COPY domain-core domain-core
COPY ticketing-api ticketing-api
COPY settlement-batch settlement-batch
COPY mock-pg mock-pg
RUN --mount=type=cache,target=/root/.gradle \
    chmod +x gradlew \
 && ./gradlew --no-daemon :${MODULE}:bootJar -x test \
 && cp $(ls ${MODULE}/build/libs/*.jar | grep -v -- '-plain.jar') /workspace/app.jar

FROM eclipse-temurin:25-jre-noble
WORKDIR /app
RUN groupadd --system app && useradd --system --gid app app
COPY --from=build /workspace/app.jar app.jar
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
