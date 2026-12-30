package com.beomsu.becommerce.order.internal;

/** 재고 확인의 상태. PENDING 에서 한 번만 끝난다. */
public enum StockCheckStatus {
    /** 확인했고 재고는 올리지 않았다 */
    NOT_RETURNED,
    /** 아직 확인하지 않았다 */
    PENDING,
    /** 재고 수량을 올렸다 */
    RESTORED
}
