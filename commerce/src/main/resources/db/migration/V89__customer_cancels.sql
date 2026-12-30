-- 고객 취소의 「정산할 취소」(ADR-098). 카드 몫이 있으면 장부 반영과 같은 트랜잭션에서 SETTLING 으로 남고 정산이 SETTLED 로 바꾼다.
-- 외래 키는 두지 않는다. 행을 넣을 때 주문 행까지 잠기면 ADR-097 의 잠금 순서가 깨진다.
-- request_key: 경로(금액 취소, 또는 어느 줄의 취소)와 고객이 보낸 멱등키의 SHA-256.
CREATE TABLE customer_cancels (
    id                   BIGINT       NOT NULL AUTO_INCREMENT,
    order_no             VARCHAR(64)  NOT NULL,
    request_key          VARCHAR(64)  NOT NULL,
    order_item_id        BIGINT       NULL,
    cancel_amount        BIGINT       NULL,
    plan_point           BIGINT       NOT NULL,
    plan_wallet          BIGINT       NOT NULL,
    plan_card            BIGINT       NOT NULL,
    plan_fully           BOOLEAN      NOT NULL,
    line_refund          BIGINT       NULL,
    below_minimum_policy VARCHAR(10)  NULL,
    status               ENUM('CLOSED_BY_OPERATOR','SETTLED','SETTLING') NOT NULL,
    refunded_point       BIGINT       NULL,
    refunded_wallet      BIGINT       NULL,
    fully_canceled       BOOLEAN      NULL,
    order_status         VARCHAR(30)  NULL,
    retry_count          INT          NOT NULL,
    next_retry_at        DATETIME(6)  NOT NULL,
    last_error           VARCHAR(100) NULL,
    closed_by            VARCHAR(100) NULL,
    close_reason         VARCHAR(500) NULL,
    closed_at            DATETIME(6)  NULL,
    unrecovered_earn     BIGINT       NULL,
    created_at           DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_cancels_request (order_no, request_key),
    KEY idx_customer_cancels_due (status, next_retry_at),
    KEY idx_customer_cancels_age (status, created_at)
) ENGINE=InnoDB;
