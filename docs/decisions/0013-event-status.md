# 0013. 공연 상태 OPEN/CLOSED를 추가한다 (설계 문서와 다름)

- **결정:** 설계 문서에 값이 없던 `event.status`에 `EventStatus { OPEN, CLOSED }`를 쓴다. 판매 가능 = `OPEN` 이고 판매 기간 `[sale_starts_at, sale_ends_at)` 안.
- **이유:** 판매 기간과 별개로 관리자가 공연을 닫을 수 있어야 한다(취소·판매 중단).
- **스키마 영향 없음:** `event.status`는 V1부터 `VARCHAR(20)`이고 CHECK가 없어 마이그레이션(V4)이 필요 없다. 값이 확정되면 CHECK를 V 파일로 추가하고 `StatusEnumSchemaTest`에 넣는다.
