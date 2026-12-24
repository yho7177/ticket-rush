-- 정산 확정·지급과 음수 이월(8단계, ADR 0033)
-- payout_amount는 계속 "그날 상세 줄 net 합"이다. 확정할 때 아래 값을 채운다. 확정 전(CALCULATED)에는 모두 NULL이다.
--   carry_in     지난 정산에서 넘겨받은 음수(0 이하)
--   final_payout 실제 지급액(0 이상)
--   carry_out    다음 정산으로 넘길 음수(0 이하)
--   payout_amount + carry_in = final_payout + carry_out
ALTER TABLE settlement
    ADD COLUMN carry_in     BIGINT      NULL AFTER payout_amount,
    ADD COLUMN final_payout BIGINT      NULL AFTER carry_in,
    ADD COLUMN carry_out    BIGINT      NULL AFTER final_payout,
    ADD COLUMN confirmed_at DATETIME(6) NULL,
    ADD COLUMN paid_at      DATETIME(6) NULL,
    -- 확정할 때 아직 확정되지 않은 행을 찾는다
    ADD INDEX idx_settlement_status_date (status, settle_date),
    -- CHECK는 NULL이면 통과하므로 IS NOT NULL을 따로 적는다
    ADD CONSTRAINT ck_settlement_carryover CHECK (
        (status = 'CALCULATED'
            AND carry_in IS NULL AND final_payout IS NULL AND carry_out IS NULL
            AND confirmed_at IS NULL AND paid_at IS NULL)
        OR
        (status IN ('CONFIRMED', 'PAID')
            AND carry_in IS NOT NULL AND final_payout IS NOT NULL AND carry_out IS NOT NULL
            AND confirmed_at IS NOT NULL
            AND carry_in <= 0 AND final_payout >= 0 AND carry_out <= 0
            AND (final_payout = 0 OR carry_out = 0)
            AND payout_amount + carry_in = final_payout + carry_out
            -- 지급 표시는 줄 돈이 있는 행에만 한다
            AND ((status = 'CONFIRMED' AND paid_at IS NULL)
                OR (status = 'PAID' AND paid_at IS NOT NULL AND final_payout > 0))));
