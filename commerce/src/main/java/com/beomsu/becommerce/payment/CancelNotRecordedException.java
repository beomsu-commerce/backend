package com.beomsu.becommerce.payment;

/**
 * PG 는 이 금액을 취소했다고 답했는데 장부 반영이 커밋되지 못했다(ADR-099). PG 에 보내기 전의 DB 오류와 구분한다.
 * 고객 취소에서만 던진다.
 */
public class CancelNotRecordedException extends PaymentException {

    public static final String CODE = "CANCEL_LEDGER_PENDING";

    private final transient String pgTransactionKey;

    public CancelNotRecordedException(String pgTransactionKey, RuntimeException cause) {
        super(CODE, "카드는 취소됐으나 장부에 반영하지 못했습니다.");
        this.pgTransactionKey = pgTransactionKey;
        initCause(cause);
    }

    public String pgTransactionKey() {
        return pgTransactionKey;
    }
}
