package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.order.idempotency.IdempotencyService;
import com.beomsu.becommerce.order.internal.CancelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 취소는 교착 때 통째로 다시 돌면 두 번 환불된다(#597). 컨트롤러가 한 번만 실행하는 쪽을 부르는지 본다. */
class CancelRerunWiringTest {

    private final IdempotencyService idempotency = mock(IdempotencyService.class);
    private final CancelController controller = new CancelController(mock(CancelService.class), idempotency);

    @Test
    @DisplayName("금액 취소와 줄 취소는 교착 때 통째로 다시 도는 실행을 쓰지 않는다")
    void cancelsRunOnce() {
        controller.cancel("ord", "key-1", new CancelController.CancelRequest(3_000, "취소"), () -> "1");
        controller.cancelLine("ord", 1L, "key-2", new CancelController.LineCancelRequest("취소"), () -> "1");

        verify(idempotency, times(2)).execute(anyString(), anyString(), anyString(), any(), any(), any());
        verify(idempotency, never()).executeRetryingDeadlock(anyString(), anyString(), anyString(), any(), any(), any());
    }
}
