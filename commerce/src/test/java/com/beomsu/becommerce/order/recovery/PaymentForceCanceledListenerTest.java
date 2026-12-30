package com.beomsu.becommerce.order.recovery;

import com.beomsu.becommerce.order.internal.ForceCancelOrderTx;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.transaction.annotation.Propagation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PaymentForceCanceledListenerTest {

    private final ForceCancelOrderTx tx = mock(ForceCancelOrderTx.class);
    private final PaymentForceCanceledListener listener = new PaymentForceCanceledListener(tx);
    private final PaymentForceCanceledEvent event = new PaymentForceCanceledEvent(1, "ORD-1", 2, 3_000);

    @Test
    @DisplayName("잠금 · 버전 충돌은 3번째 시도까지 다시 한다")
    void retriesConflicts() {
        doThrow(new CannotAcquireLockException("교착")).doThrow(new OptimisticLockingFailureException("버전"))
                .doNothing().when(tx).apply(event);

        listener.on(event);

        verify(tx, times(3)).apply(event);
    }

    @Test
    @DisplayName("3번 모두 충돌하면 던져서 발행 기록에 남긴다")
    void givesUpAfterThreeAttempts() {
        doThrow(new CannotAcquireLockException("교착")).when(tx).apply(event);

        assertThatThrownBy(() -> listener.on(event)).isInstanceOf(CannotAcquireLockException.class);

        verify(tx, times(3)).apply(event);
    }

    @Test
    @DisplayName("충돌이 아닌 실패는 바로 던진다")
    void doesNotRetryOtherFailures() {
        doThrow(new IllegalStateException("결제 진행 중")).when(tx).apply(event);

        assertThatThrownBy(() -> listener.on(event)).isInstanceOf(IllegalStateException.class);

        verify(tx).apply(event);
    }

    @Test
    @DisplayName("리스너에는 트랜잭션이 없다. 있으면 충돌한 시도의 롤백 표시가 남아 다시 할 수 없다")
    void listenerHasNoTransaction() throws Exception {
        var annotation = PaymentForceCanceledListener.class
                .getDeclaredMethod("on", PaymentForceCanceledEvent.class)
                .getAnnotation(ApplicationModuleListener.class);

        assertThat(annotation.propagation()).isEqualTo(Propagation.NOT_SUPPORTED);
    }
}
