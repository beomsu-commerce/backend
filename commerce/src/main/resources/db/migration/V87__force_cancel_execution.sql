-- 강제 취소의 트랜잭션 분리(ADR-095). 새 컬럼은 NULL 허용이거나 기본값이 있어 옛 버전의 저장이 실패하지 않는다.

-- active_force_cancel_id: 진행 중인 강제 취소 요청. 있으면 같은 결제의 다른 취소를 멈춘다.
-- force_cancel_count    : 반영된 취소 중 강제 취소의 건수. 고객 취소 순번(=PG 멱등키)에서 뺀다.
ALTER TABLE payments
    ADD COLUMN active_force_cancel_id BIGINT NULL,
    ADD COLUMN force_cancel_count INT NOT NULL DEFAULT 0;

-- 상태 값은 뒤에만 더한다. 선언 순서는 ForceCancelStatus 와 같다.
ALTER TABLE force_cancel_requests
    MODIFY COLUMN status ENUM('REQUESTED','EXECUTED','REJECTED','EXECUTING','FAILED','OUTCOME_UNKNOWN') NOT NULL,
    ADD COLUMN execution_no INT NOT NULL DEFAULT 0,
    ADD COLUMN approved_at DATETIME(6) NULL,
    ADD COLUMN lease_until DATETIME(6) NULL,
    ADD COLUMN next_check_at DATETIME(6) NULL,
    ADD COLUMN marker_token VARCHAR(16) NULL,
    ADD COLUMN failure_reason VARCHAR(300) NULL,
    ADD COLUMN pg_transaction_key VARCHAR(200) NULL,
    ADD COLUMN resolved_by VARCHAR(100) NULL,
    ADD COLUMN resolve_note VARCHAR(500) NULL,
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
