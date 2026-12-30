package com.beomsu.becommerce.order.recovery;

import com.beomsu.becommerce.order.internal.ForceCancelOrderTx;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 강제 취소를 주문 · 적립에 반영한다(ADR-097).
 *
 * <p>리스너에는 트랜잭션을 두지 않는다. 바깥 트랜잭션이 있으면 충돌한 시도의 롤백 표시가 남아 다시 할 수 없다.
 * 끝내 실패하면 이벤트 발행 기록에 미완료로 남는다.
 */
@Component
class PaymentForceCanceledListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentForceCanceledListener.class);
    private static final int MAX_ATTEMPTS = 3;

    private final ForceCancelOrderTx tx;

    PaymentForceCanceledListener(ForceCancelOrderTx tx) {
        this.tx = tx;
    }

    @ApplicationModuleListener(propagation = Propagation.NOT_SUPPORTED)
    void on(PaymentForceCanceledEvent event) {
        for (int attempt = 1; ; attempt++) {
            try {
                tx.apply(event);
                return;
            } catch (ConcurrencyFailureException e) {
                // 잠금 실패 · 교착 · 버전 충돌은 전체가 롤백된 실패라 다시 해도 된다
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                log.warn("강제 취소 반영 충돌, 다시 시도 requestId={} attempt={}", event.requestId(), attempt);
                backOff(attempt, e);
            }
        }
    }

    private static void backOff(int attempt, RuntimeException cause) {
        try {
            Thread.sleep((long) ThreadLocalRandom.current().nextInt(20, 51) * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cause;
        }
    }
}
