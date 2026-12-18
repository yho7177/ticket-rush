-- 예매 도메인 테이블 7개
-- 관계: organizer 1:N event 1:N ticket_grade, member 1:N reservation 1:1 payment 1:N refund
-- 금액은 전부 BIGINT(원 단위)

CREATE TABLE member (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    email      VARCHAR(255) NOT NULL,
    name       VARCHAR(100) NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_member_email UNIQUE (email)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE organizer (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    name              VARCHAR(100) NOT NULL,
    -- 플랫폼 수수료율. 0.0500 = 5%
    platform_fee_rate DECIMAL(5,4) NOT NULL,
    created_at        DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT ck_organizer_fee_rate CHECK (platform_fee_rate >= 0 AND platform_fee_rate < 1)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE event (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    organizer_id   BIGINT       NOT NULL,
    title          VARCHAR(200) NOT NULL,
    venue          VARCHAR(200) NOT NULL,
    starts_at      DATETIME(6)  NOT NULL,
    sale_starts_at DATETIME(6)  NOT NULL,
    sale_ends_at   DATETIME(6)  NOT NULL,
    status         VARCHAR(20)  NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_event_organizer (organizer_id),
    CONSTRAINT fk_event_organizer FOREIGN KEY (organizer_id) REFERENCES organizer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ticket_grade (
    id                 BIGINT      NOT NULL AUTO_INCREMENT,
    event_id           BIGINT      NOT NULL,
    name               VARCHAR(50) NOT NULL,
    price              BIGINT      NOT NULL,
    total_quantity     INT         NOT NULL,
    remaining_quantity INT         NOT NULL,
    -- 낙관적 락
    version            BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT fk_ticket_grade_event FOREIGN KEY (event_id) REFERENCES event (id),
    -- 초과 판매 방지
    CONSTRAINT ck_ticket_grade_remaining CHECK (remaining_quantity >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE reservation (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    event_id        BIGINT      NOT NULL,
    ticket_grade_id BIGINT      NOT NULL,
    member_id       BIGINT      NOT NULL,
    quantity        INT         NOT NULL,
    status          VARCHAR(20) NOT NULL,
    expires_at      DATETIME(6) NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    created_at      DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    -- 한 회원은 한 공연을 한 번만 예매
    CONSTRAINT uk_reservation_event_member UNIQUE (event_id, member_id),
    CONSTRAINT uk_reservation_idempotency_key UNIQUE (idempotency_key),
    -- 만료 대상 조회 (status = PENDING_PAYMENT AND expires_at < now)
    INDEX idx_reservation_status_expires (status, expires_at),
    CONSTRAINT fk_reservation_event FOREIGN KEY (event_id) REFERENCES event (id),
    CONSTRAINT fk_reservation_ticket_grade FOREIGN KEY (ticket_grade_id) REFERENCES ticket_grade (id),
    CONSTRAINT fk_reservation_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT ck_reservation_status CHECK (status IN ('PENDING_PAYMENT', 'CONFIRMED', 'CANCELLED', 'EXPIRED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE payment (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    reservation_id BIGINT      NOT NULL,
    pg_tx_id       VARCHAR(64) NOT NULL,
    amount         BIGINT      NOT NULL,
    status         VARCHAR(20) NOT NULL,
    approved_at    DATETIME(6) NULL,
    cancelled_at   DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_payment_pg_tx_id UNIQUE (pg_tx_id),
    -- reservation 1:1 payment
    CONSTRAINT uk_payment_reservation UNIQUE (reservation_id),
    INDEX idx_payment_approved_at (approved_at),
    CONSTRAINT fk_payment_reservation FOREIGN KEY (reservation_id) REFERENCES reservation (id),
    CONSTRAINT ck_payment_status CHECK (status IN ('READY', 'APPROVED', 'FAILED', 'CANCELLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE refund (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    payment_id      BIGINT       NOT NULL,
    amount          BIGINT       NOT NULL,
    pg_refund_tx_id VARCHAR(64)  NOT NULL,
    reason          VARCHAR(255) NULL,
    refunded_at     DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_refund_pg_refund_tx_id UNIQUE (pg_refund_tx_id),
    CONSTRAINT fk_refund_payment FOREIGN KEY (payment_id) REFERENCES payment (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
