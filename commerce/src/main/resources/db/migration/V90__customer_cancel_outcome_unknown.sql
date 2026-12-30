-- 결과를 모르는 고객 취소(ADR-099). 카드 몫이 있는 취소는 PG 에 보내기 직전에 SENDING 으로 남고, 결과를 모르면 OUTCOME_UNKNOWN,
-- 환불되지 않았다고 확정하면 NOT_CANCELED 가 된다. 확정되면 같은 행이 SETTLING 으로 바뀌어 ADR-098 의 정산을 탄다.
-- in_flight_order_no: SENDING, OUTCOME_UNKNOWN 일 때만 주문번호. 유니크라 한 주문에 결과가 정해지지 않은 카드 취소는 하나뿐이다.
-- settling_at: SETTLING 이 된 시각. 정산 지연 경보가 이 시각부터 센다. 기존 행은 created_at 으로 채운다.
-- 옛 서버가 행을 넣을 수 있게 새 열은 모두 NULL 을 받는다.
ALTER TABLE customer_cancels
    MODIFY COLUMN status ENUM('CLOSED_BY_OPERATOR','NOT_CANCELED','OUTCOME_UNKNOWN','SENDING','SETTLED','SETTLING') NOT NULL,
    ADD COLUMN payment_id         BIGINT       NULL,
    ADD COLUMN cancel_seq         INT          NULL,
    ADD COLUMN marker             VARCHAR(40)  NULL,
    ADD COLUMN cancel_reason      VARCHAR(400) NULL,
    ADD COLUMN lease_until        DATETIME(6)  NULL,
    ADD COLUMN claimed_at         DATETIME(6)  NULL,
    ADD COLUMN in_flight_order_no VARCHAR(64)  NULL,
    ADD COLUMN unknown_reason     VARCHAR(100) NULL,
    ADD COLUMN pg_transaction_key VARCHAR(200) NULL,
    ADD COLUMN settling_at        DATETIME(6)  NULL,
    ADD COLUMN resolved_by        VARCHAR(100) NULL,
    ADD COLUMN resolve_reason     VARCHAR(500) NULL,
    ADD COLUMN resolved_at        DATETIME(6)  NULL,
    ADD UNIQUE KEY uk_customer_cancels_in_flight (in_flight_order_no),
    ADD KEY idx_customer_cancels_settling (status, settling_at);

UPDATE customer_cancels SET settling_at = created_at;
