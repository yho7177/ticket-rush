-- 만료·취소 뒤 같은 공연을 다시 예매할 수 있게 한다(ADR 0018).
-- 기존: 공연당 회원 1건(UNIQUE(event_id, member_id)) → 변경: 공연당 회원의 "판매 중인" 예매 1건.
-- MySQL은 부분 인덱스가 없어, 판매 중(결제 대기·확정)일 때만 member_id를 갖고 나머지는 NULL인 생성 열에 UNIQUE를 건다.
-- UNIQUE는 NULL을 여러 개 허용하므로 만료·취소된 예매는 몇 건이든 남을 수 있다.
ALTER TABLE reservation
    ADD COLUMN active_member_id BIGINT
        GENERATED ALWAYS AS (CASE WHEN status IN ('PENDING_PAYMENT', 'CONFIRMED') THEN member_id END) STORED,
    ADD CONSTRAINT uk_reservation_event_active_member UNIQUE (event_id, active_member_id);

-- 새 UNIQUE가 event_id로 시작하므로 fk_reservation_event의 인덱스 역할을 이어받는다
ALTER TABLE reservation
    DROP INDEX uk_reservation_event_member,
    ADD INDEX idx_reservation_event_member (event_id, member_id);
