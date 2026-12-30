package com.beomsu.becommerce.order.internal;

/** 고객 취소 한 건의 상태(ADR-098, ADR-099). */
public enum CustomerCancelStatus {
    /** PG 에 보내기 직전에 커밋했다. 임대가 지나도록 남아 있으면 보낸 요청이 결과를 남기지 못한 것이다 */
    SENDING,
    /** 보냈으나 결과를 모른다. 조회나 사람이 확정할 때까지 이 주문의 새 취소를 받지 않는다 */
    OUTCOME_UNKNOWN,
    /** 환불되지 않았다고 조회나 사람이 확정했다 */
    NOT_CANCELED,
    /** 장부에는 반영됐고 주문 정산이 남았다. 끝날 때까지 이 주문의 새 취소를 받지 않는다 */
    SETTLING,
    SETTLED,
    /** 마치지 못해 사람이 마감했다 */
    CLOSED_BY_OPERATOR;

    /** 카드 환불 여부가 정해지지 않은 상태. */
    boolean unresolved() {
        return this == SENDING || this == OUTCOME_UNKNOWN;
    }
}
