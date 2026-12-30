package com.beomsu.becommerce.order.recovery;

import com.beomsu.becommerce.order.internal.ForceCancelOrderTx;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;

/** 다른 패키지의 시나리오가 리스너의 재시도까지 거쳐 이벤트를 넘기게 한다. */
public final class ForceCancelDelivery {

    private ForceCancelDelivery() {
    }

    public static void viaListener(ForceCancelOrderTx tx, PaymentForceCanceledEvent event) {
        new PaymentForceCanceledListener(tx).on(event);
    }
}
