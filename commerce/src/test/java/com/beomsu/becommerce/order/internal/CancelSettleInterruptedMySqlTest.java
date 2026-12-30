package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.idempotency.IdempotencyService;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * 취소가 PG 와 결제 장부에 반영된 뒤 주문 정산 전에 끊겼을 때, 같은 요청을 다시 해도 <b>한 번만 환불되고 주문이 마무리되는지</b> 실 MySQL 로 본다.
 *
 * <p>정산 트랜잭션 안의 적립 회수에서 예외를 내 정산만 롤백시킨다. 앞의 PG 취소와 장부 반영은 이미 커밋돼 있다.
 */
@Tag("integration")
@SpringBootTest
class CancelSettleInterruptedMySqlTest extends StockReservationTestSupport {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CancelSettleInterrupted");
    }

    @MockitoBean
    ResilientPgClient pgClient;

    @MockitoSpyBean
    PointService pointService;

    @Autowired
    CancelService cancelService;

    @Autowired
    IdempotencyService idempotencyService;

    private final LedgerPgStub pg = new LedgerPgStub();
    private final long userId = user();
    private final String idempotencyKey = UUID.randomUUID().toString();
    private String paymentKey;
    private String orderNo;
    private long productId;

    @BeforeEach
    void paidOrder() {
        when(pgClient.approve(any())).thenAnswer(i -> pg.approve(i.getArgument(0)));
        when(pgClient.cancel(any())).thenAnswer(i -> pg.cancel(i.getArgument(0)));
        paymentKey = "pk-" + UUID.randomUUID();
        productId = product(1);
        orderNo = order(userId, productId);
        pay(orderNo, userId, paymentKey);
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    @Test
    @DisplayName("대조군: 끊기지 않은 부분 취소는 한 번 환불된다")
    void uninterrupted() {
        assertThat(cancel(3_000).refundedCard()).isEqualTo(3_000);
        assertRefundedOnce(3_000);
    }

    @Test
    @DisplayName("부분 취소의 정산이 끊긴 뒤 고객이 같은 요청을 다시 보내도 한 번만 환불된다")
    void customerRetriesPartialCancel() {
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertThatThrownBy(() -> cancel(3_000)).isInstanceOf(CancelPendingException.class);
        assertRefundedOnce(3_000);

        tryCancel(3_000);

        assertRefundedOnce(3_000);
        assertSettled();
    }

    @Test
    @DisplayName("부분 취소의 정산이 교착으로 롤백돼 자동으로 다시 돌아도 한 번만 환불된다")
    void deadlockRerunsPartialCancel() {
        failSettleOnce(new CannotAcquireLockException("교착"));

        tryCancel(3_000);

        assertRefundedOnce(3_000);
        assertSettled();
    }

    @Test
    @DisplayName("전액 취소의 정산이 끊긴 뒤 다시 요청하면 주문이 닫히고 재고가 돌아온다")
    void customerRetriesFullCancel() {
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertThatThrownBy(() -> cancel(10_000)).isInstanceOf(CancelPendingException.class);

        tryCancel(10_000);

        assertSoftly(s -> {
            s.assertThat(pg.refunded(paymentKey)).as("PG 환불액").isEqualTo(10_000);
            s.assertThat(orderStatus(orderNo)).as("주문").isEqualTo("CANCELED");
            s.assertThat(stock(productId)).as("재고").isEqualTo(1);
        });
    }

    private void assertSettled() {
        assertThat(jdbc.queryForList("select status from customer_cancels where order_no = ?", String.class, orderNo))
                .as("정산").containsExactly("SETTLED");
    }

    private void failSettleOnce(RuntimeException failure) {
        doThrow(failure).doCallRealMethod().when(pointService).reverseEarn(anyLong(), anyLong(), anyString());
    }

    /** 컨트롤러와 같은 길. 같은 멱등키로 다시 보내면 고객에게는 같은 요청이다. */
    private CancelResult cancel(long amount) {
        return idempotencyService.execute(idempotencyKey, "/cancel-test", "POST", amount, CancelResult.class,
                () -> cancelService.cancel(orderNo, amount, "취소", userId, idempotencyKey));
    }

    private void tryCancel(long amount) {
        try {
            System.out.printf("다시 한 취소 %d 성공: %s%n", amount, cancel(amount));
        } catch (RuntimeException e) {
            System.out.printf("다시 한 취소 %d 거절: %s%n", amount, e.getMessage());
        }
    }

    private void assertRefundedOnce(long amount) {
        assertSoftly(s -> {
            s.assertThat(pg.refunded(paymentKey)).as("PG 환불액").isEqualTo(amount);
            s.assertThat(10_000 - jdbc.queryForObject("select balance_amount from payments where order_no = ?",
                    Long.class, orderNo)).as("장부 환불액").isEqualTo(amount);
        });
    }
}
