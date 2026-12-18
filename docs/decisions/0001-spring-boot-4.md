# 0001. Spring Boot 3.5 대신 4.1을 쓴다

- **결정:** Spring Boot 4.1.4, Java 25, Spring Batch 6.
- **이유:** 3.5는 이미 OSS 지원이 끝났다. 새로 시작하는 프로젝트라 마이그레이션 비용이 없고, Batch 6·Jakarta EE 11 등 현재 세대 API로 시작하는 편이 낫다.
- **대가:** 자료가 3.x보다 적다. 4.x에서 바뀐 점(모듈별로 쪼개진 starter, 예: `starter-webmvc`·`starter-batch-jdbc`, auto-configuration 패키지 이동)을 직접 확인하며 진행한다.
