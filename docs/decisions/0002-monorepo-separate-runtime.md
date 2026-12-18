# 0002. API와 배치를 한 저장소에 두고 실행은 분리한다

- **결정:** Gradle 멀티모듈 한 저장소(`domain-core`, `ticketing-api`, `settlement-batch`, `mock-pg`). 앱은 각자 jar·컨테이너로 따로 뜬다.
- **이유:** 스키마와 도메인 규칙(`domain-core`)을 한 번에 바꾸고 함께 테스트할 수 있다. 실행을 나누면 선착순 트래픽 폭주와 정산 배치가 서로의 CPU·메모리·장애에 영향을 주지 않는다.
- **대가:** 배포 단위가 여럿이다. Dockerfile 하나에 `ARG MODULE`로 세 이미지를 만들어 관리 비용을 줄였다.
