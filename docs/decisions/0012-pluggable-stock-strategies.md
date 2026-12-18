# 0012. 재고 차감 전략 5개를 설정으로 갈아 끼운다

- **결정:** `StockDecreaseStrategy` 구현 5개(pessimistic, optimistic, conditional, redisson, redis-lua)를 모두 빈으로 두고 `ticketing.stock.strategy`로 하나를 고른다. 기본값은 `conditional`.
- **이유:** 같은 동시성 테스트(재고 100, 요청 1,000)로 전략을 나란히 검증하고, 3단계 부하 테스트에서 설정만 바꿔 비교한다. 트랜잭션은 전략이 잡는다. 분산락은 커밋 뒤에 풀어야 하는 등 락 범위가 전략마다 달라서다.
- **기본값이 conditional인 이유:** 외부 의존 없이 SQL 한 문장으로 확인과 차감이 끝나고, 아래 측정에서도 DB 전략 중 가장 빨랐다.

| 전략 | 1,000 동시 요청 (재고 100) |
|---|---|
| redis-lua | 1.4초 |
| conditional | 1.6초 |
| optimistic | 1.9초 (재시도 50회, 10ms + 지터) |
| pessimistic | 2.1초 |
| redisson | 4.9초 |

> 개발 PC의 Testcontainers에서 한 번 잰 값이다(자원 제한 없음, Hikari 기본 10개). 순서를 보는 참고값이며, 비교 측정은 3단계에서 고정 자원으로 한다.
