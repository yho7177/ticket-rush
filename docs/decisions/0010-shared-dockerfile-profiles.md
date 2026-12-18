# 0010. 공용 Dockerfile 하나와 local/docker 프로필

- **결정:** 루트 `Dockerfile` 하나(멀티 스테이지, `ARG MODULE`)로 앱 3개 이미지를 만든다. 앱 설정은 `application.yml` 공통 + `application-local.yml`(localhost) / `application-docker.yml`(compose 서비스명)으로 나누고, 기본 프로필은 `local`이다.
- **이유:** 빌드 방식이 한 곳에 있어 JDK·JVM 옵션을 바꿀 때 세 앱이 어긋나지 않는다. IntelliJ에서는 프로필 지정 없이 바로 실행되고, compose만 `SPRING_PROFILES_ACTIVE=docker`를 준다.
- **대가:** `settings.gradle.kts`가 모든 모듈을 include하므로 이미지 빌드 때 모듈 전체를 복사한다(Gradle 9은 없는 모듈 디렉터리를 오류로 본다).
