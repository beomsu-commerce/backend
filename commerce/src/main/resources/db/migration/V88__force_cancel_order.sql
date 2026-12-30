-- 강제 취소 뒤의 주문 처리(ADR-097). 새 컬럼은 NULL 허용이라 옛 버전의 저장이 실패하지 않는다.

-- source_key: 같은 요청의 적립 회수를 한 번만 남긴다. 강제 취소 회수는 'FORCE_CANCEL:{요청 번호}'
ALTER TABLE point_histories
    ADD COLUMN source_key VARCHAR(64) NULL,
    ADD UNIQUE KEY uk_point_histories_source_key (source_key);

-- 재고를 되돌리지 않고 닫은 주문. 주문마다 한 행이고 사람이 한 번 결정한다.
CREATE TABLE stock_checks (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    order_no   VARCHAR(64)  NOT NULL,
    status     ENUM('NOT_RETURNED','PENDING','RESTORED') NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    decided_by VARCHAR(100) NULL,
    decided_at DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_stock_checks_order_no (order_no),
    KEY idx_stock_checks_status (status, created_at)
) ENGINE=InnoDB;
