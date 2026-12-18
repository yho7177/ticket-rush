# 0003. 스키마와 Batch 메타 테이블을 Flyway로 관리한다

- **결정:** 모든 테이블은 `domain-core/src/main/resources/db/migration`의 SQL로 만든다. JPA는 `ddl-auto=validate`, Batch는 `initialize-schema=never`.
- **이유:** UNIQUE·CHECK 같은 동시성 방어 제약(중복 예매, 초과 판매)을 SQL로 명시하고 리뷰할 수 있다. 스키마 변경 이력이 버전으로 남고, 테스트·로컬·운영이 같은 스크립트를 쓴다.
- **Batch 메타:** 사용하는 spring-batch-core(6.0.7)의 `schema-mysql.sql`을 V3로 그대로 복사했다. 버전을 올리면 새 V 파일로 추가한다.
