package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.idempotency.IdempotencyService;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import com.beomsu.becommerce.wallet.WalletService;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 고객이 한 번 요청한 취소와 결제가 교착으로 롤백돼 다시 돌아도 <b>돈은 한 번만 움직이는지</b> 실 MySQL 로 본다(#597).
 *
 * <p>정산 트랜잭션 안의 적립 처리에서 교착 예외를 내 그 트랜잭션만 롤백시킨다. PG 호출과 장부 반영은 이미 끝나 있다.
 */
@Tag("integration")
@SpringBootTest
class CancelDeadlockMySqlTest extends StockReservationTestSupport {

    private static final CannotAcquireLockException DEADLOCK =
            new CannotAcquireLockException("Deadlock found when trying to get lock");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CancelDeadlock");
    }

    @MockitoBean
    ResilientPgClient pgClient;

    @MockitoSpyBean
    PointService pointService;

    @Autowired
    CancelService cancelService;

    @Autowired
    PaymentService paymentService;

    @Autowired
    CancelTx cancelTx;

    @Autowired
    WalletService walletService;

    @Autowired
    IdempotencyService idempotencyService;

    private final LedgerPgStub pg = new LedgerPgStub();
    private final long userId = user();
    private String paymentKey;
    private String orderNo;
    private long productId;

    @BeforeEach
    void order() {
        when(pgClient.approve(any())).thenAnswer(i -> pg.approve(i.getArgument(0)));
        when(pgClient.cancel(any())).thenAnswer(i -> pg.cancel(i.getArgument(0)));
        when(pgClient.query(anyString(), any())).thenAnswer(i -> pg.query(i.getArgument(0)));
        paymentKey = "pk-" + UUID.randomUUID();
        productId = product(1);
        orderNo = order(userId, productId);
    }

    @Test
    @DisplayName("부분 취소의 정산이 교착 뒤 다시 돌아도 한 번만 환불되고 정산까지 끝난다")
    void partialCancel() {
        paid();
        deadlockOnReverseEarn(1);

        CancelResult result = once(() -> cancelService.cancel(orderNo, 3_000, "취소", userId, UUID.randomUUID().toString()), CancelResult.class);

        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertCardRefunded(3_000);
        assertThat(earnReversed()).as("적립 회수").isEqualTo(30);
    }

    @Test
    @DisplayName("포인트를 함께 쓴 주문의 전액 취소가 교착 뒤 다시 돌면 포인트와 재고도 한 번만 돌아온다")
    void fullCancelWithPoints() {
        paid();
        pointService.earn(userId, 10_000, "seed-" + orderNo);
        pointService.use(userId, 2_000, orderNo);
        deadlockOnReverseEarn(2);

        CancelResult result = once(() -> cancelService.cancel(orderNo, 12_000, "취소", userId, UUID.randomUUID().toString()), CancelResult.class);

        assertThat(result.fullyCanceled()).isTrue();
        assertCardRefunded(10_000);
        assertSoftly(s -> {
            s.assertThat(jdbc.queryForList("select amount from point_histories where order_no = ? and type = 'REFUND'",
                    Long.class, orderNo)).as("포인트 환불 이력").containsExactly(2_000L);
            s.assertThat(orderStatus(orderNo)).as("주문").isEqualTo("CANCELED");
            s.assertThat(stock(productId)).as("재고").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("줄 취소의 정산이 교착 뒤 다시 돌아도 한 번만 환불되고 줄과 재고가 마무리된다")
    void lineCancel() {
        paid();
        long itemId = jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id "
                + "where o.order_no = ?", Long.class, orderNo);
        deadlockOnReverseEarn(1);

        once(() -> cancelService.cancelLine(orderNo, itemId, "취소", userId, UUID.randomUUID().toString()), CancelResult.class);

        assertCardRefunded(10_000);
        assertThat(orderStatus(orderNo)).isEqualTo("CANCELED");
        assertThat(stock(productId)).isEqualTo(1);
    }

    @Test
    @DisplayName("정산이 계속 교착이면 202 로 답하고 환불은 한 번에서 멈춘다")
    void keepsDeadlocking() {
        paid();
        deadlockOnReverseEarn(3);

        assertThatThrownBy(() -> once(() -> cancelService.cancel(orderNo, 3_000, "취소", userId, UUID.randomUUID().toString()), CancelResult.class))
                .isInstanceOf(CancelPendingException.class);

        assertCardRefunded(3_000);
    }

    @Test
    @DisplayName("같은 잔액으로 계획한 두 취소 가운데 하나가 끝난 뒤 정산하는 쪽은 포인트와 월렛을 또 돌려주지 않는다")
    void settlesAfterAnotherCancelFinished() {
        paid();
        pointService.earn(userId, 10_000, "seed-" + orderNo);
        pointService.use(userId, 2_000, orderNo);
        walletService.charge(userId, 5_000);
        walletService.use(userId, 1_000, orderNo);
        CancelTx.Plan first = cancelTx.plan(orderNo, 3_000, userId);
        CancelTx.Plan second = cancelTx.plan(orderNo, 3_000, userId);

        cancelTx.settle(orderNo, first);

        assertThatThrownBy(() -> cancelTx.settle(orderNo, second))
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_STATE_MISMATCH"));
        assertThat(jdbc.queryForList("select amount from point_histories where order_no = ? and type = 'REFUND'",
                Long.class, orderNo)).as("포인트 환불 이력").containsExactly(2_000L);
        assertThat(jdbc.queryForList("select amount from wallet_transactions where order_no = ? and type = 'REFUND'",
                Long.class, orderNo)).as("월렛 환불 이력").containsExactly(1_000L);
    }

    @Test
    @DisplayName("전액 취소가 카드를 환불하는 사이 포인트만 돌려주는 취소가 끝나도 주문이 닫히고 포인트는 한 번만 돌아온다")
    void pointCancelFinishesWhileFullCancelIsInPg() {
        pointService.earn(userId, 10_000, "seed-" + orderNo);
        checkoutService.confirm(orderNo, paymentKey, Money.krw(8_000), 2_000, 0, userId);
        CancelTx.Plan full = cancelTx.plan(orderNo, 10_000, userId);
        cancelService.cancel(orderNo, 2_000, "포인트만", userId, UUID.randomUUID().toString());
        paymentService.cancelByOrderNo(orderNo, Money.krw(8_000), "전액");

        CancelResult result = cancelTx.settle(orderNo, full);

        assertThat(result.refundedPoint()).as("이번에 돌려준 포인트").isZero();
        assertThat(jdbc.queryForList("select amount from point_histories where order_no = ? and type = 'REFUND'",
                Long.class, orderNo)).as("포인트 환불 이력").containsExactly(2_000L);
        assertThat(orderStatus(orderNo)).isEqualTo("CANCELED");
        assertThat(stock(productId)).isEqualTo(1);
        assertThat(earnReversed()).as("적립 회수").isEqualTo(80);
    }

    @Test
    @DisplayName("줄 취소의 정산이 교착으로 롤백된 사이 온 취소는 앞 정산을 마치고 409 이고, 다시 요청하면 재고가 한 번씩 돌아온다")
    void fullCancelFinishesBeforeLineSettleRetries() {
        long other = product(1);
        String two = checkoutService.createOrder(userId,
                List.of(new OrderLine(productId, 1), new OrderLine(other, 1))).orderNo();
        checkoutService.confirm(two, "pk-" + UUID.randomUUID(), Money.krw(20_000), 0, 0, userId);
        long itemId = jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id "
                + "where o.order_no = ? and i.product_id = ?", Long.class, two, productId);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<String> rejected = new AtomicReference<>();
        doAnswer(i -> {
            if (first.compareAndSet(true, false)) {
                // 롤백으로 주문 잠금이 풀린 뒤, 정산을 다시 하기 전에 나머지 취소가 온다
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        CompletableFuture.runAsync(() -> assertThatThrownBy(() -> cancelService.cancel(two, 10_000, "나머지",
                                userId, UUID.randomUUID().toString()))
                                .satisfies(e -> rejected.set(((OrderException) e).code()))).join();
                    }
                });
                throw DEADLOCK;
            }
            return i.callRealMethod();
        }).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());

        once(() -> cancelService.cancelLine(two, itemId, "취소", userId, UUID.randomUUID().toString()), CancelResult.class);

        assertThat(rejected).hasValue("CANCEL_IN_PROGRESS");
        assertThat(stock(productId)).as("줄 취소한 상품").isEqualTo(1);
        cancelService.cancel(two, 10_000, "나머지", userId, UUID.randomUUID().toString());
        assertThat(orderStatus(two)).isEqualTo("CANCELED");
        assertThat(stock(productId)).as("줄 취소한 상품").isEqualTo(1);
        assertThat(stock(other)).as("나머지 상품").isEqualTo(1);
    }

    @Test
    @DisplayName("결제 승인은 교착 뒤 처음부터 다시 돌아도 PG 승인이 한 번이고 주문은 PAID 다")
    void approvalIsSentOnce() {
        doThrow(DEADLOCK).doCallRealMethod().when(pointService).earn(anyLong(), anyLong(), anyString());

        assertThatThrownBy(() -> idempotencyService.executeRetryingDeadlock(UUID.randomUUID().toString(), "/test", "POST",
                orderNo, CheckoutResult.class,
                () -> checkoutService.confirm(orderNo, paymentKey, Money.krw(10_000), 0, 0, userId)))
                .as("다시 돌면서 앞 시도의 승인을 PG 에서 확인해, 이미 결제됐다고 답한다")
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("ORDER_ALREADY_PAID"));

        verify(pgClient, times(1)).approve(any());
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
        assertThat(payments(orderNo)).isEqualTo(1);
    }

    private void paid() {
        pay(orderNo, userId, paymentKey);
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    private void deadlockOnReverseEarn(int count) {
        var stubber = doThrow(DEADLOCK);
        for (int i = 1; i < count; i++) {
            stubber = stubber.doThrow(DEADLOCK);
        }
        stubber.doCallRealMethod().when(pointService).reverseEarn(anyLong(), anyLong(), anyString());
    }

    /** 취소 컨트롤러와 같은 길로 한 번만 요청한다. */
    private <T> T once(Supplier<T> action, Class<T> type) {
        return idempotencyService.execute(UUID.randomUUID().toString(), "/test", "POST", orderNo, type, action);
    }

    private void assertCardRefunded(long amount) {
        assertSoftly(s -> {
            s.assertThat(pg.refunded(paymentKey)).as("PG 환불액").isEqualTo(amount);
            s.assertThat(pg.cancelCalls()).as("PG 취소 호출").hasSize(1);
            s.assertThat(10_000 - jdbc.queryForObject("select balance_amount from payments where order_no = ?",
                    Long.class, orderNo)).as("장부 환불액").isEqualTo(amount);
        });
    }

    private long earnReversed() {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from point_histories "
                + "where order_no = ? and type = 'EARN_REVERSAL'", Long.class, orderNo);
    }
}
