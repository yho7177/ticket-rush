# 0017. 결제·환불·취소의 Idempotency-Key는 서블릿 필터 + Redis 24시간

- **결정:** `POST /api/reservations/{id}/payments`, `POST /api/payments/{id}/refunds`, `DELETE /api/reservations/{id}`에 `Idempotency-Key`가 오면, 첫 응답(상태 코드·본문)을 Redis 해시 `idem:{회원}:{메서드}:{경로}:{키}`에 24시간 두고 같은 키에는 그대로 돌려준다(`Idempotent-Replayed: true`).
- **인터셉터가 아니라 필터로:** 응답 본문을 감싸 저장해야 해서 `OncePerRequestFilter` + `ContentCachingResponseWrapper`가 맞다. HandlerInterceptor로는 본문을 바꿔 쓸 수 없다.
- **처리 중 중복은 409:** 처음 요청이 끝나기 전 같은 키가 오면 `SET NX EX 60` 락에 막혀 `REQUEST_IN_PROGRESS`. 락을 얻은 뒤에는 저장된 응답을 한 번 더 본다. 조회와 락 사이에 앞 요청이 끝났으면 그 응답을 돌려준다.
- **5xx는 저장하지 않는다:** PG 장애(503) 뒤에 같은 키로 다시 시도할 수 있어야 한다. 4xx(거절·만료 등)는 저장한다.
- **202(결과 모름)도 저장한다:** 같은 키로 다시 보내면 계속 READY가 온다. 최종 결과는 `GET /api/reservations/{id}/payment`로 본다. 키를 바꿔 다시 결제하면 `PAYMENT_IN_PROGRESS`/`ALREADY_PAID`라 이중 결제는 안 된다.
- **Redis가 죽으면 키 없이 처리한다:** 중복 결제는 DB 쪽(예매당 결제 1건 UNIQUE, 조건부 UPDATE, PG의 주문 번호 중복 거절)이 막는다.
- **예매 생성은 대상이 아니다:** 2단계부터 DB `reservation.idempotency_key`로 처리하고 있다(ADR 0011).
