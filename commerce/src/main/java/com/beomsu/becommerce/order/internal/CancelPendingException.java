package com.beomsu.becommerce.order.internal;

/**
 * 카드 환불은 확정됐고 주문 정산이 남았다(202, ADR-098). 예외로 던져 멱등 기록에 저장되지 않게 한다. 저장하면 정산이 끝난
 * 뒤에도 같은 키가 「처리 중」을 받는다.
 */
public class CancelPendingException extends OrderException {

    public static final String CODE = "CANCEL_SETTLEMENT_PENDING";

    CancelPendingException(boolean needsOperator) {
        super(CODE, needsOperator
                ? "카드는 환불됐습니다. 나머지를 확인하고 있습니다. 새로 취소하지 말고 잠시 뒤 주문을 확인해 주세요."
                : "카드 환불은 확정됐습니다. 나머지 처리는 서버가 마칩니다. 새로 취소하지 말고 잠시 뒤 주문을 확인해 주세요.");
    }
}
