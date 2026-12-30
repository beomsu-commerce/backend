package com.beomsu.becommerce.order.internal;

/** 고객 취소 한 건의 정산 상태(ADR-098). */
public enum CustomerCancelStatus {
    /** 장부에는 반영됐고 주문 정산이 남았다. 끝날 때까지 이 주문의 새 취소를 받지 않는다 */
    SETTLING,
    SETTLED,
    /** 정산을 마치지 못해 사람이 마감했다 */
    CLOSED_BY_OPERATOR
}
