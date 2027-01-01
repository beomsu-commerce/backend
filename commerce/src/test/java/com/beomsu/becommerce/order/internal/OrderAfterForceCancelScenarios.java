package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.inventory.InventoryException;
import com.beomsu.becommerce.order.OrderCouponSubsidyChangedEvent;
import com.beomsu.becommerce.order.recovery.ForceCancelDelivery;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelService;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.wallet.WalletService;
import com.beomsu.becommerce.reconciliation.integrity.IntegrityCheckService;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.shared.Money;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

/**
 * ADR-097 7절의 검증 표. 이벤트 처리 시점을 테스트가 정하려고 {@link #deliver} 로 직접 반영한다.
 * H2(기본 스위트)와 실 MySQL(통합) 두 곳에서 같은 시나리오를 돌린다.
 */
abstract class OrderAfterForceCancelScenarios {

    static class Probe {
        private final List<PaymentForceCanceledEvent> forced = new CopyOnWriteArrayList<>();
        private final List<OrderCouponSubsidyChangedEvent> subsidies = new CopyOnWriteArrayList<>();

        @TransactionalEventListener
        void forced(PaymentForceCanceledEvent event) {
            forced.add(event);
        }

        @TransactionalEventListener
        void subsidy(OrderCouponSubsidyChangedEvent event) {
            subsidies.add(event);
        }

        public List<PaymentForceCanceledEvent> forcedOf(String orderNo) {
            return forced.stream().filter(e -> e.orderNo().equals(orderNo)).toList();
        }

        public List<OrderCouponSubsidyChangedEvent> subsidiesOf(String orderNo) {
            return subsidies.stream().filter(e -> e.orderNo().equals(orderNo)).toList();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean
        Probe forceCancelProbe() {
            return new Probe();
        }
    }

    /** 잠금을 쥔 쪽을 세워 두는 문. */
    static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void hold() {
            entered.countDown();
            await(release);
        }
    }

    static final ThreadLocal<Boolean> MANUAL = ThreadLocal.withInitial(() -> false);

    @Autowired OrderRepository orders;
    @Autowired CheckoutTx checkoutTx;
    @Autowired CancelTx cancelTx;
    @Autowired CancelService cancelService;
    @Autowired PaymentService paymentService;
    @Autowired ForceCancelService forceCancelService;
    @Autowired ForceCancelOrderTx forceCancelOrderTx;
    @Autowired StockCheckService stockCheckService;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired Probe probe;
    @MockitoSpyBean PointService pointService;
    @Autowired WalletService walletService;

    private final ExecutorService pool = Executors.newCachedThreadPool();

    /** 재고 {@code quantity} 인 10,000원 상품. */
    abstract long product(int quantity);

    abstract long user();

    abstract LedgerPgStub pg();

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    // ---- 순차 시나리오 ----

    @Test
    @DisplayName("카드만 쓴 주문의 전액 강제 취소: CANCELED, 적립 회수, 재고 그대로, 확인 목록에 남음")
    void fullForceCancelClosesOrder() {
        Paid p = paid(10_000, 0);
        assertThat(balance(p)).isEqualTo(100);

        deliver(force(p, 10_000));

        assertClosedWithoutRestock(p);
        assertThat(balance(p)).isZero();
        assertThat(violates(Invariant.ORDER_PAID_PAYMENT_NOT_DONE, p.orderNo())).isFalse();
        assertThat(violates(Invariant.RESERVATION_LEFT_OPEN, p.orderNo())).isFalse();
    }

    @Test
    @DisplayName("부분 강제 취소: PAID 로 남고 그 금액의 적립만 회수")
    void partialForceCancelReversesOnlyItsShare() {
        Paid p = paid(10_000, 0);

        deliver(force(p, 3_000));

        assertThat(status(p)).isEqualTo("PAID");
        assertThat(reversed(p)).isEqualTo(30);
        assertThat(checks(p)).isEmpty();
    }

    @ParameterizedTest(name = "포인트 6,000 · 카드 4,000, 고객이 {0} 으로 나눠 돌려받음")
    @CsvSource({"6000", "2000;4000"})
    @DisplayName("혼합 결제의 카드 전액 강제 취소: PAID, 고객이 남은 몫을 취소하면 PG 호출 없이 닫히고 재고가 돌아옴")
    void mixedOrderClosesWhenCustomerCancelsTheRest(String parts) {
        Paid p = paid(4_000, 6_000);

        deliver(force(p, 4_000));

        assertThat(status(p)).isEqualTo("PAID");
        assertThat(reversed(p)).isEqualTo(40);
        assertThat(pointService.refundableAmount(p.orderNo())).isEqualTo(6_000);
        int pgCalls = pg().cancelCalls().size();

        List<Long> amounts = Arrays.stream(parts.split(";")).map(Long::parseLong).toList();
        for (int i = 0; i < amounts.size(); i++) {
            CancelResult result = cancelService.cancel(p.orderNo(), amounts.get(i), "변심", p.userId(), UUID.randomUUID().toString());
            assertThat(result.refundedCard()).isZero();
            assertThat(status(p)).isEqualTo(i == amounts.size() - 1 ? "CANCELED" : "PAID");
        }

        assertThat(pg().cancelCalls()).hasSize(pgCalls);
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("10,000원을 3,333 · 3,333 · 3,334원으로 강제 취소: CANCELED, 적립 100 모두 회수")
    void roundingLeftoverIsSweptOnClose() {
        Paid p = paid(10_000, 0);

        deliver(force(p, 3_333));
        deliver(force(p, 3_333));
        deliver(force(p, 3_334));

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(checks(p)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("부분 강제 취소 이벤트 둘이 뒤바뀌어 와도 같은 결과")
    void outOfOrderEvents() {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent first = force(p, 3_000);
        PaymentForceCanceledEvent second = force(p, 7_000);

        deliver(second);
        deliver(first);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(100);
    }

    @Test
    @DisplayName("고객 취소의 카드 반영과 정산 사이에 강제 취소와 반영이 끝남: 정산이 주문을 닫음")
    void settleClosesAfterForceCancelBetweenApplyAndSettle() {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 8_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        deliver(force(p, 2_000));
        assertThat(status(p)).isEqualTo("PAID");

        CancelResult result = settle(p, plan);

        assertThat(result.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(result.fullyCanceled()).isFalse();
        assertClosedWithoutRestock(p);
        assertThat(balance(p)).isEqualTo(6_000);
    }

    @Test
    @DisplayName("고객이 계획한 뒤 강제 취소가 끝나고 고객 취소가 정산됨: 주문이 닫힘")
    void settleClosesOrderWithoutWaitingForListener() {
        Paid p = paid(10_000, 0);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 3_000, p.userId());
        PaymentForceCanceledEvent event = force(p, 7_000);
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(3_000), "변심");

        settle(p, plan);

        assertClosedWithoutRestock(p);
        deliver(event);
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(balance(p)).isZero();
        assertThat(checks(p)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("줄 취소와 강제 취소가 겹침: 줄 표시 · 그 줄의 재고 · 부담분 이벤트가 남고, 확인 목록은 남은 줄만 올림")
    void lineCancelOverlapsForceCancel() {
        long userId = user();
        long first = product(3);
        long second = product(3);
        String orderNo = orders.saveAndFlush(Order.create(userId,
                List.of(OrderItem.of(first, "A", 10_000, 1), OrderItem.of(second, "B", 10_000, 1)),
                new CouponTerms("SHARED2000", 2_000, 0, 6_000))).getOrderNo();
        long paymentId = pay(orderNo, userId, 18_000, 0);
        Paid p = new Paid(orderNo, paymentId, userId, first);
        long itemId = jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id"
                + " where o.order_no = ? and i.product_id = ?", Long.class, orderNo, first);

        CancelTx.Plan plan = cancelTx.planLine(orderNo, itemId, userId, LineCancelCalculator.BelowMinimumPolicy.KEEP);
        paymentService.cancelByOrderNo(orderNo, Money.krw(9_000), "변심");
        deliver(force(p, 9_000));
        assertThat(status(p)).isEqualTo("CANCELED");
        // 줄 취소의 정산이 남은 동안에는 확인을 끝낼 수 없다. 끝내면 그 줄의 재고가 두 번 오른다
        assertCode(() -> stockCheckService.decide(checkId(p), "RESTORED", "admin1"), "CANCEL_IN_PROGRESS");
        assertThat(checks(p)).containsExactly("PENDING");

        settle(p, plan);

        assertThat(jdbc.queryForObject("select count(*) from order_items where id = ? and canceled_at is not null",
                Integer.class, itemId)).isEqualTo(1);
        assertThat(stock(first)).isEqualTo(3);
        assertThat(stock(second)).isEqualTo(2);
        assertThat(probe.subsidiesOf(orderNo)).hasSize(1);

        StockCheckService.DecisionResult decided = stockCheckService.decide(checkId(p), "RESTORED", "admin1");

        assertThat(decided.restored()).containsExactly(new StockCheckService.RestoredStock(second, 1));
        assertThat(stock(first)).isEqualTo(3);
        assertThat(stock(second)).isEqualTo(3);
    }

    @Test
    @DisplayName("줄 취소의 임대가 지나 운영자가 재고를 되돌린 뒤 늦은 정산이 와도 재고는 한 번만 오름")
    void lateLineSettleAfterRestored() {
        Paid p = paid(10_000, 0);
        CancelTx.Plan plan = cancelTx.planLine(p.orderNo(), itemId(p), p.userId(),
                LineCancelCalculator.BelowMinimumPolicy.KEEP);
        deliver(force(p, 10_000));
        jdbc.update("update orders set line_cancel_started_at = null where order_no = ?", p.orderNo());
        stockCheckService.decide(checkId(p), "RESTORED", "admin1");
        assertThat(stock(p.productId())).isEqualTo(3);

        settle(p, plan);

        assertThat(stock(p.productId())).isEqualTo(3);
    }

    @Test
    @DisplayName("앞 결제 시도의 늦은 이벤트는 새로 결제한 주문과 적립을 바꾸지 않음")
    void lateEventOfOldAttemptIsIgnored() {
        Paid p = paid(10_000, 0);
        // 현재 시도보다 앞선 시도의 결제 번호
        PaymentForceCanceledEvent old = new PaymentForceCanceledEvent(9_000_000 + p.paymentId(), p.orderNo(),
                p.paymentId() - 1, 10_000);

        deliver(old);

        assertThat(status(p)).isEqualTo("PAID");
        assertThat(reversed(p)).isZero();
        assertThat(checks(p)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PAYMENT_IN_PROGRESS"})
    @DisplayName("결제 진행 중인 주문이면 예외를 내 발행 기록에 남긴다")
    void inProgressOrderIsHeld(OrderStatus held) {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent event = force(p, 10_000);
        jdbc.update("update orders set status = ? where order_no = ?", held.name(), p.orderNo());

        assertThatThrownBy(() -> deliver(event)).isInstanceOf(IllegalStateException.class);

        assertThat(status(p)).isEqualTo(held.name());
        assertThat(reversed(p)).isZero();

        jdbc.update("update orders set status = 'PAID' where order_no = ?", p.orderNo());
        deliver(event);
        assertClosedWithoutRestock(p);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"FAILED", "EXPIRED", "PENDING_PAYMENT"})
    @DisplayName("그 밖의 상태의 주문은 할 일 없이 끝낸다")
    void otherStatusesAreLeftAlone(OrderStatus other) {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent event = force(p, 10_000);
        jdbc.update("update orders set status = ? where order_no = ?", other.name(), p.orderNo());

        deliver(event);

        assertThat(status(p)).isEqualTo(other.name());
        assertThat(reversed(p)).isZero();
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("주문이 없으면 할 일 없이 끝낸다")
    void missingOrderIsIgnored() {
        deliver(new PaymentForceCanceledEvent(1, "no-such-order-" + UUID.randomUUID(), 1, 10_000));
    }

    @Test
    @DisplayName("같은 이벤트를 두 번 처리해도 적립 회수는 한 번")
    void sameEventTwice() {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent event = force(p, 3_000);

        deliver(event);
        deliver(event);

        assertThat(reversed(p)).isEqualTo(30);
        assertThat(balance(p)).isEqualTo(70);
    }

    @Test
    @DisplayName("회수와 닫기 사이에 끊기면 모두 롤백되고, 다시 처리해 한 번만 회수")
    void interruptedBetweenReversalAndClose() {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent event = force(p, 10_000);
        doAnswer(i -> {
            throw new IllegalStateException("닫기 직전 중단");
        }).when(pointService).reverseRemainingEarn(anyLong(), anyString());

        assertThatThrownBy(() -> deliver(event)).hasMessageContaining("닫기 직전 중단");

        assertThat(status(p)).isEqualTo("PAID");
        assertThat(reversed(p)).isZero();
        assertThat(balance(p)).isEqualTo(100);
        assertThat(checks(p)).isEmpty();

        doCallRealMethod().when(pointService).reverseRemainingEarn(anyLong(), anyString());
        deliver(event);
        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(100);
    }

    @Test
    @DisplayName("적립을 다 쓴 뒤의 강제 취소: 포인트 잔액은 음수, 주문은 CANCELED")
    void spentEarnDoesNotBlockClose() {
        Paid p = paid(10_000, 0);
        pointService.use(p.userId(), 100, "spent-" + UUID.randomUUID());

        deliver(force(p, 10_000));

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(balance(p)).isEqualTo(-100);
    }

    @Test
    @DisplayName("고객 취소만 있으면 전과 같음: 끝수 적립이 남고 확인 목록에 적지 않음")
    void customerOnlyCancelIsUnchanged() {
        Paid p = paid(10_000, 0);

        cancelService.cancel(p.orderNo(), 3_333, "변심", p.userId(), UUID.randomUUID().toString());
        cancelService.cancel(p.orderNo(), 3_333, "변심", p.userId(), UUID.randomUUID().toString());
        cancelService.cancel(p.orderNo(), 3_334, "변심", p.userId(), UUID.randomUUID().toString());

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(reversed(p)).isEqualTo(99);
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("같은 잔액으로 계획한 다른 고객 취소가 먼저 끝나면 포인트를 또 돌려주지 않고 거절")
    void overlappingCustomerSettleDoesNotRefundTwice() {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan first = cancelTx.plan(p.orderNo(), 4_000, p.userId());
        CancelTx.Plan second = cancelTx.plan(p.orderNo(), 4_000, p.userId());
        settle(p, first);

        assertThatThrownBy(() -> cancelTx.settle(p.orderNo(), second))
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_STATE_MISMATCH"));

        assertThat(pointService.refundableAmount(p.orderNo())).isEqualTo(2_000);
    }

    @Test
    @DisplayName("동시: 카드 환불이 끝난 고객 취소 둘의 정산은 줄을 서서 둘 다 끝남")
    void overlappingSettlesBothFinish() throws Exception {
        Paid p = paid(10_000, 0);
        CancelTx.Plan first = cancelTx.plan(p.orderNo(), 3_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(3_000), "변심");
        CancelTx.Plan second = cancelTx.plan(p.orderNo(), 2_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        Gate gate = new Gate();

        CompletableFuture<Void> held = holdSettle(p, first, gate);
        CompletableFuture<Void> waiting = async(() -> settle(p, second));
        assertBlocked(waiting);
        gate.release.countDown();
        done(held);
        done(waiting);

        assertThat(reversed(p)).isEqualTo(50);
        assertThat(status(p)).isEqualTo("PAID");
    }

    @Test
    @DisplayName("같은 잔액으로 계획한 부분 취소 둘이 합쳐 잔액을 모두 쓰면 주문이 닫히고 재고가 돌아옴")
    void overlappingPartialsThatUseUpBalanceClose() {
        Paid p = paid(8_000, 2_000);
        CancelTx.Plan large = cancelTx.plan(p.orderNo(), 9_000, p.userId());
        cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), UUID.randomUUID().toString());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(7_000), "변심");

        CancelResult result = settle(p, large);

        assertThat(result.refundedPoint()).isZero();
        assertThat(result.fullyCanceled()).isTrue();
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("마지막 줄 취소가 카드를 환불하는 사이 포인트만 돌려주는 취소가 끝나도 주문이 닫힘")
    void lastLineClosesAfterPointOnlyCancel() {
        Paid p = paid(8_000, 2_000);
        int pgCalls = pg().cancelCalls().size();
        CancelTx.Plan line = cancelTx.planLine(p.orderNo(), itemId(p), p.userId(),
                LineCancelCalculator.BelowMinimumPolicy.KEEP);
        cancelService.cancel(p.orderNo(), 2_000, "변심", p.userId(), UUID.randomUUID().toString());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(8_000), "변심");

        CancelResult result = settle(p, line);

        assertThat(result.refundedPoint()).as("이번에 돌려준 포인트").isZero();
        assertThat(jdbc.queryForList("select amount from point_histories where order_no = ? and type = 'REFUND'",
                Long.class, p.orderNo())).as("포인트 환불 이력").containsExactly(2_000L);
        assertThat(pg().cancelCalls()).as("PG 취소 호출").hasSize(pgCalls + 1);
        assertThat(paymentService.cardBalance(p.orderNo())).isZero();
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(reversed(p)).isEqualTo(80);
    }

    @ParameterizedTest(name = "포인트 {0}, 카드 {1}")
    @CsvSource({"0, 20000"})
    @DisplayName("마지막이 아닌 줄 취소와 금액 취소가 합쳐 잔액을 모두 쓰면 주문이 닫히고 상품마다 재고가 한 번 돌아옴")
    void lineAndAmountCancelsThatUseUpBalanceClose(long point, long card) {
        long userId = user();
        long first = product(3);
        long second = product(3);
        if (point > 0) {
            pointService.earn(userId, point, "seed-" + UUID.randomUUID());
        }
        String orderNo = orders.saveAndFlush(Order.create(userId, List.of(
                OrderItem.of(first, "A", 10_000, 1), OrderItem.of(second, "B", 10_000, 1)))).getOrderNo();
        long paymentId = 0;
        if (card > 0) {
            paymentId = pay(orderNo, userId, card, point);
        } else {
            // 포인트로만 낸 주문은 결제 행이 없다
            Order order = orders.findByOrderNo(orderNo).orElseThrow();
            order.startPayment();
            order.markPaid();
            orders.saveAndFlush(order);
            pointService.use(userId, point, orderNo);
        }
        Paid p = new Paid(orderNo, paymentId, userId, first);
        long itemId = jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id"
                + " where o.order_no = ? and i.product_id = ?", Long.class, orderNo, first);
        int firstBefore = stock(first);
        int secondBefore = stock(second);
        CancelTx.Plan line = cancelTx.planLine(orderNo, itemId, userId, LineCancelCalculator.BelowMinimumPolicy.KEEP);
        cancelService.cancel(orderNo, 10_000, "변심", userId, UUID.randomUUID().toString());
        if (card > 0) {
            paymentService.cancelByOrderNo(orderNo, Money.krw(10_000), "변심");
        }

        settle(p, line);

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(first) - firstBefore).as("줄 취소한 상품의 돌아온 재고").isEqualTo(1);
        assertThat(stock(second) - secondBefore).as("나머지 상품의 돌아온 재고").isEqualTo(1);
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("카드 몫 없는 줄 취소의 계획 뒤 금액 취소가 끝나면 409 이고, 남은 전액을 취소하면 닫히고 상품마다 재고가 한 번 돌아옴")
    void cardlessLineCancelIsRejectedAfterAnotherCancel() {
        long userId = user();
        long first = product(3);
        long second = product(3);
        pointService.earn(userId, 20_000, "seed-" + UUID.randomUUID());
        String orderNo = orders.saveAndFlush(Order.create(userId, List.of(
                OrderItem.of(first, "A", 10_000, 1), OrderItem.of(second, "B", 10_000, 1)))).getOrderNo();
        Order order = orders.findByOrderNo(orderNo).orElseThrow();
        order.startPayment();
        order.markPaid();
        orders.saveAndFlush(order);
        pointService.use(userId, 20_000, orderNo);
        long itemId = jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id"
                + " where o.order_no = ? and i.product_id = ?", Long.class, orderNo, first);
        int firstBefore = stock(first);
        int secondBefore = stock(second);
        CancelTx.Plan line = cancelTx.planLine(orderNo, itemId, userId, LineCancelCalculator.BelowMinimumPolicy.KEEP);
        cancelService.cancel(orderNo, 10_000, "변심", userId, UUID.randomUUID().toString());

        assertCode(() -> cancelTx.settle(orderNo, line), "CANCEL_STATE_MISMATCH");

        assertThat(pointService.refundableAmount(orderNo)).isEqualTo(10_000);
        assertThat(stock(first) - firstBefore).isZero();
        cancelService.cancel(orderNo, 10_000, "변심", userId, UUID.randomUUID().toString());
        assertThat(jdbc.queryForObject("select status from orders where order_no = ?", String.class, orderNo))
                .isEqualTo("CANCELED");
        assertThat(stock(first) - firstBefore).isEqualTo(1);
        assertThat(stock(second) - secondBefore).isEqualTo(1);
    }

    @Test
    @DisplayName("월렛이 남은 주문은 카드 전액 강제 취소 뒤에도 PAID, 고객이 월렛 몫을 취소하면 닫힘")
    void walletLeftKeepsOrderOpen() {
        long userId = user();
        long productId = product(3);
        walletService.charge(userId, 6_000);
        String orderNo = orders.saveAndFlush(Order.create(userId,
                List.of(OrderItem.of(productId, "상품", 10_000, 1)))).getOrderNo();
        String key = "pk-" + UUID.randomUUID();
        long paymentId = checkoutTx.reserve(orderNo, key, Money.krw(4_000), 0, 6_000, userId).paymentId();
        checkoutTx.settle(orderNo, paymentId, Money.krw(4_000), 0, 6_000,
                paymentService.pgApprove(orderNo, key, Money.krw(4_000)));
        Paid p = new Paid(orderNo, paymentId, userId, productId);

        deliver(force(p, 4_000));

        assertThat(status(p)).isEqualTo("PAID");
        assertThat(checks(p)).isEmpty();

        cancelService.cancel(orderNo, 6_000, "변심", userId, UUID.randomUUID().toString());

        assertThat(walletService.balance(userId)).isEqualTo(6_000);
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(productId)).isEqualTo(3);
        assertThat(reversed(p)).isEqualTo(100);
    }

    @Test
    @DisplayName("부분 강제 취소 뒤 고객이 남은 전액을 취소해 닫으면 끝수 적립까지 회수")
    void customerCloseAfterForceReversesRemainingEarn() {
        Paid p = paid(10_000, 0);
        deliver(force(p, 3_333));

        cancelService.cancel(p.orderNo(), 6_667, "변심", p.userId(), UUID.randomUUID().toString());

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(reversed(p)).isEqualTo(100);
    }

    private long itemId(Paid p) {
        return jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id"
                + " where o.order_no = ?", Long.class, p.orderNo());
    }

    // ---- 재고 확인 ----

    @Test
    @DisplayName("NOT_RETURNED 는 기록만 남기고 재고를 바꾸지 않았다고 알린다. 다시 누르면 409")
    void notReturnedOnlyRecords() {
        Paid p = closed();

        StockCheckService.DecisionResult result = stockCheckService.decide(checkId(p), "NOT_RETURNED", "admin1");

        assertThat(result.stockChanged()).isFalse();
        assertThat(result.restored()).isEmpty();
        assertThat(result.message()).contains("바꾸지 않았습니다");
        assertThat(stock(p.productId())).isEqualTo(2);
        assertCode(() -> stockCheckService.decide(checkId(p), "RESTORED", "admin2"), "STOCK_CHECK_ALREADY_DECIDED");
        assertThat(stock(p.productId())).isEqualTo(2);
        assertThat(decidedBy(p)).isEqualTo("admin1");
    }

    @Test
    @DisplayName("재고 복원이 실패하면 결정이 남지 않고 다시 할 수 있음")
    void failedRestockLeavesCheckPending() {
        Paid p = closed();
        jdbc.update("delete from stock where product_id = ?", p.productId());

        assertInventoryCode(() -> stockCheckService.decide(checkId(p), "RESTORED", "admin1"), "STOCK_CHECK_RESTORE_FAILED");

        assertThat(checks(p)).containsExactly("PENDING");
        assertThat(decidedBy(p)).isNull();
        jdbc.update("insert into stock (product_id, quantity, version) values (?, 2, 0)", p.productId());
        assertThat(stockCheckService.decide(checkId(p), "RESTORED", "admin1").restored())
                .containsExactly(new StockCheckService.RestoredStock(p.productId(), 1));
        assertThat(stock(p.productId())).isEqualTo(3);
    }

    @Test
    @DisplayName("없는 항목과 모르는 결정은 거절")
    void invalidDecisions() {
        Paid p = closed();
        assertCode(() -> stockCheckService.decide(Long.MAX_VALUE, "RESTORED", "admin1"), "STOCK_CHECK_NOT_FOUND");
        assertCode(() -> stockCheckService.decide(checkId(p), "PENDING", "admin1"), "INVALID_REQUEST");
        assertThat(checks(p)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("재고 확인이 24시간 넘게 남으면 정합성 검사에 잡히고, 끝내면 사라짐")
    void overdueStockCheck() {
        Paid p = closed();
        IntegrityCheckService integrity = new IntegrityCheckService(jdbc, 0);
        age(p, 23);
        assertThat(integrity.samples(Invariant.STOCK_CHECK_OVERDUE, java.time.Duration.ZERO, 100))
                .doesNotContain(p.orderNo());
        age(p, 25);
        assertThat(integrity.samples(Invariant.STOCK_CHECK_OVERDUE, java.time.Duration.ZERO, 100))
                .contains(p.orderNo());

        stockCheckService.decide(checkId(p), "NOT_RETURNED", "admin1");

        assertThat(integrity.samples(Invariant.STOCK_CHECK_OVERDUE, java.time.Duration.ZERO, 100))
                .doesNotContain(p.orderNo());
    }

    // ---- 동시 처리. 순서는 잠금과 신호로 만든다 ----

    @Test
    @DisplayName("동시: 고객 정산이 주문을 먼저 잠그고 이벤트 처리가 기다림")
    void settleFirstThenEvent() throws Exception {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 8_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        PaymentForceCanceledEvent event = force(p, 2_000);
        Gate gate = new Gate();
        CompletableFuture<Void> settle = holdSettle(p, plan, gate);

        CompletableFuture<Void> listener = async(() -> deliver(event));
        assertBlocked(listener);
        gate.release.countDown();
        done(settle);
        done(listener);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(40);
        assertThat(pointService.refundableAmount(p.orderNo())).isZero();
    }

    @Test
    @DisplayName("동시: 이벤트 처리가 주문을 먼저 잠그고 고객 정산이 기다림")
    void eventFirstThenSettle() throws Exception {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 8_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        PaymentForceCanceledEvent event = force(p, 2_000);
        Gate gate = holdListener();

        CompletableFuture<Void> listener = async(() -> deliver(event));
        await(gate.entered);
        CompletableFuture<Void> settle = async(() -> settle(p, plan));
        assertBlocked(settle);
        gate.release.countDown();
        done(listener);
        done(settle);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(40);
        assertThat(pointService.refundableAmount(p.orderNo())).isZero();
    }

    @Test
    @DisplayName("동시: 이벤트 처리가 주문을 닫으며 버전을 올려도, 기다리던 카드만의 고객 정산은 성공")
    void listenerCloseDoesNotFailWaitingSettle() throws Exception {
        Paid p = paid(10_000, 0);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 3_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(3_000), "변심");
        PaymentForceCanceledEvent event = force(p, 7_000);
        Gate gate = holdListener();

        CompletableFuture<Void> listener = async(() -> deliver(event));
        await(gate.entered);
        CompletableFuture<Void> settle = async(() -> settle(p, plan));
        assertBlocked(settle);
        gate.release.countDown();
        done(listener);
        done(settle);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(balance(p)).isZero();
    }

    @Test
    @DisplayName("동시: 같은 이벤트 둘과 고객 정산. 교착 없이 끝나고 한 번 처리한 것과 같음")
    void duplicateEventsAndSettle() throws Exception {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 8_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        PaymentForceCanceledEvent event = force(p, 2_000);
        Gate gate = holdListener();

        CompletableFuture<Void> first = async(() -> deliver(event));
        await(gate.entered);
        CompletableFuture<Void> second = async(() -> deliver(event));
        CompletableFuture<Void> settle = async(() -> settle(p, plan));
        assertBlocked(second);
        assertBlocked(settle);
        gate.release.countDown();
        done(first);
        done(second);
        done(settle);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(40);
        assertThat(balance(p)).isEqualTo(6_000);
        assertThat(checks(p)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("동시: 처리 중 끊긴 이벤트를 기다리던 정산이 끝난 뒤 다시 처리해도 한 번만 회수")
    void interruptedEventRedeliveredAfterWaitingSettle() throws Exception {
        Paid p = paid(10_000, 0);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 3_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(3_000), "변심");
        PaymentForceCanceledEvent event = force(p, 7_000);
        Gate gate = new Gate();
        AtomicBoolean once = new AtomicBoolean();
        doAnswer(i -> {
            i.callRealMethod();
            if (once.compareAndSet(false, true)) {
                gate.hold();
                throw new IllegalStateException("회수 뒤 중단");
            }
            return null;
        }).when(pointService).reverseEarnOnce(anyLong(), anyLong(), anyString(), anyString());

        CompletableFuture<Void> listener = async(() -> deliver(event));
        await(gate.entered);
        CompletableFuture<Void> settle = async(() -> settle(p, plan));
        assertBlocked(settle);
        gate.release.countDown();
        assertThatThrownBy(() -> done(listener)).hasMessageContaining("회수 뒤 중단");
        done(settle);
        deliver(event);

        assertClosedWithoutRestock(p);
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(balance(p)).isZero();
    }

    @ParameterizedTest(name = "{0} 가 먼저, {1} 가 기다림")
    @CsvSource({"RESTORED,RESTORED", "RESTORED,NOT_RETURNED", "NOT_RETURNED,RESTORED"})
    @DisplayName("동시: 두 관리자의 결정은 먼저 끝난 하나만 남고 수량도 그 결정과 맞음")
    void concurrentDecisions(String first, String second) throws Exception {
        Paid p = closed();
        long id = checkId(p);
        Gate gate = new Gate();
        CompletableFuture<Void> winner = async(() -> transaction.executeWithoutResult(s -> {
            stockCheckService.decide(id, first, "admin1");
            gate.hold();
        }));
        await(gate.entered);

        CompletableFuture<Void> loser = async(() -> stockCheckService.decide(id, second, "admin2"));
        assertBlocked(loser);
        gate.release.countDown();
        done(winner);
        assertCode(() -> done(loser), "STOCK_CHECK_ALREADY_DECIDED");

        assertThat(checks(p)).containsExactly(first);
        assertThat(decidedBy(p)).isEqualTo("admin1");
        assertThat(stock(p.productId())).isEqualTo("RESTORED".equals(first) ? 3 : 2);
        assertCode(() -> stockCheckService.decide(id, "RESTORED", "admin1"), "STOCK_CHECK_ALREADY_DECIDED");
        assertThat(stock(p.productId())).isEqualTo("RESTORED".equals(first) ? 3 : 2);
    }

    // ---- 교착으로 한쪽이 롤백될 때. 교착은 그 트랜잭션의 마지막 쓰기 뒤에 주입해 롤백할 것이 있게 한다 ----

    @Test
    @DisplayName("교착: 고객 정산이 져도 카드 · 포인트 환불은 한 번이고 주문이 마무리됨")
    void customerSettleLosesDeadlock() {
        Paid p = paid(4_000, 6_000);
        deliver(force(p, 2_000));
        int pgCalls = pg().cancelCalls().size();
        AtomicBoolean once = new AtomicBoolean();
        doAnswer(i -> {
            i.callRealMethod();
            if (once.compareAndSet(false, true)) {
                throw new CannotAcquireLockException("교착 주입");
            }
            return null;
        }).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());

        cancelService.cancel(p.orderNo(), 8_000, "변심", p.userId(), UUID.randomUUID().toString());

        assertThat(once).isTrue();
        assertThat(pg().cancelCalls()).hasSize(pgCalls + 1);
        assertThat(balance(p)).isEqualTo(6_000);
        assertThat(pointService.refundableAmount(p.orderNo())).isZero();
        assertThat(reversed(p)).isEqualTo(40);
        // 고객의 계획이 남은 전액이라 고객 취소로 닫힌다. 재고가 돌아오고 확인 목록에는 없다
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(checks(p)).isEmpty();
    }

    @Test
    @DisplayName("교착: 고객 정산이 롤백된 사이 이벤트 처리가 주문을 닫아도 정산 재시도가 성공")
    void listenerClosesBetweenDeadlockedSettleAndRetry() {
        Paid p = paid(10_000, 0);
        PaymentForceCanceledEvent event = force(p, 7_000);
        int pgCalls = pg().cancelCalls().size();
        AtomicBoolean once = new AtomicBoolean();
        doAnswer(i -> {
            i.callRealMethod();
            if (once.compareAndSet(false, true)) {
                // 롤백이 끝나 주문 잠금이 풀린 직후, 재시도 전에 이벤트를 처리한다
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        done(async(() -> deliver(event)));
                    }
                });
                throw new CannotAcquireLockException("교착 주입");
            }
            return null;
        }).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());

        cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), UUID.randomUUID().toString());

        assertThat(pg().cancelCalls()).hasSize(pgCalls + 1);
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(balance(p)).isZero();
        assertClosedWithoutRestock(p);
    }

    @Test
    @DisplayName("교착: 이벤트 처리가 져도 새 트랜잭션에서 다시 해 회수 · 환불이 한 번이고 주문이 마무리됨")
    void listenerLosesDeadlock() throws Exception {
        Paid p = paid(4_000, 6_000);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 8_000, p.userId());
        paymentService.cancelByOrderNo(p.orderNo(), Money.krw(2_000), "변심");
        PaymentForceCanceledEvent event = force(p, 2_000);
        int pgCalls = pg().cancelCalls().size();
        Gate gate = new Gate();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(i -> {
            i.callRealMethod();
            if (attempts.incrementAndGet() == 1) {
                gate.hold();
                throw new CannotAcquireLockException("교착 주입");
            }
            return null;
        }).when(pointService).reverseEarnOnce(anyLong(), anyLong(), anyString(), anyString());

        CompletableFuture<Void> listener = async(() -> {
            MANUAL.set(true);
            try {
                ForceCancelDelivery.viaListener(forceCancelOrderTx, event);
            } finally {
                MANUAL.set(false);
            }
        });
        await(gate.entered);
        CompletableFuture<Void> settle = async(() -> settle(p, plan));
        assertBlocked(settle);
        gate.release.countDown();
        done(listener);
        done(settle);

        assertThat(attempts).hasValue(2);
        assertThat(pg().cancelCalls()).hasSize(pgCalls);
        assertThat(balance(p)).isEqualTo(6_000);
        assertThat(reversed(p)).isEqualTo(40);
        assertClosedWithoutRestock(p);
    }

    // ---- 도우미 ----

    record Paid(String orderNo, long paymentId, long userId, long productId) {
    }

    /** 10,000원 상품 하나(재고 3)를 결제한 PAID 주문. */
    Paid paid(long card, long point) {
        long userId = user();
        long productId = product(3);
        if (point > 0) {
            pointService.earn(userId, point, "seed-" + UUID.randomUUID());
        }
        String orderNo = orders.saveAndFlush(Order.create(userId,
                List.of(OrderItem.of(productId, "상품", 10_000, 1)))).getOrderNo();
        return new Paid(orderNo, pay(orderNo, userId, card, point), userId, productId);
    }

    private long pay(String orderNo, long userId, long card, long point) {
        String key = "pk-" + UUID.randomUUID();
        long paymentId = checkoutTx.reserve(orderNo, key, Money.krw(card), point, 0, userId).paymentId();
        checkoutTx.settle(orderNo, paymentId, Money.krw(card), point, 0,
                paymentService.pgApprove(orderNo, key, Money.krw(card)));
        return paymentId;
    }

    /** 카드 전액 강제 취소로 닫힌 주문. 재고는 2. */
    Paid closed() {
        Paid p = paid(10_000, 0);
        deliver(force(p, 10_000));
        assertThat(checks(p)).containsExactly("PENDING");
        return p;
    }

    PaymentForceCanceledEvent force(Paid p, long amount) {
        long id = forceCancelService.request(p.paymentId(), amount, "분쟁 정정", "maker").id();
        assertThat(forceCancelService.approve(id, "checker").status()).isEqualTo("EXECUTED");
        return probe.forcedOf(p.orderNo()).stream().filter(e -> e.requestId() == id).findFirst().orElseThrow();
    }

    void deliver(PaymentForceCanceledEvent event) {
        MANUAL.set(true);
        try {
            forceCancelOrderTx.apply(event);
        } finally {
            MANUAL.set(false);
        }
    }

    CancelResult settle(Paid p, CancelTx.Plan plan) {
        return cancelTx.settle(p.orderNo(), plan);
    }

    private CompletableFuture<Void> holdSettle(Paid p, CancelTx.Plan plan, Gate gate) {
        CompletableFuture<Void> settle = async(() -> transaction.executeWithoutResult(s -> {
            cancelTx.settle(p.orderNo(), plan);
            gate.hold();
        }));
        await(gate.entered);
        return settle;
    }

    /** 처음 오는 강제 취소 반영을 주문 잠금을 쥔 채로 세운다. */
    private Gate holdListener() {
        Gate gate = new Gate();
        AtomicReference<Gate> once = new AtomicReference<>(gate);
        doAnswer(i -> {
            Gate g = once.getAndSet(null);
            if (g != null) {
                g.hold();
            }
            return i.callRealMethod();
        }).when(pointService).reverseEarnOnce(anyLong(), anyLong(), anyString(), any());
        return gate;
    }

    private CompletableFuture<Void> async(Runnable work) {
        return CompletableFuture.runAsync(work, pool);
    }

    /** 앞 트랜잭션이 잠금을 놓기 전에는 끝나지 않는다. */
    private static void assertBlocked(CompletableFuture<?> work) {
        assertThatThrownBy(() -> work.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    /** 끝날 때까지 기다리고, 실패했으면 원래 예외를 던진다. */
    private static void done(CompletableFuture<?> work) {
        try {
            work.get(60, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : new IllegalStateException(e.getCause());
        } catch (InterruptedException | TimeoutException e) {
            throw new IllegalStateException("끝나지 않음", e);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(60, TimeUnit.SECONDS)).as("신호").isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void assertCode(ThrowingWork work, String code) {
        assertThatThrownBy(work::run)
                .isInstanceOfSatisfying(OrderException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    static void assertInventoryCode(ThrowingWork work, String code) {
        assertThatThrownBy(work::run)
                .isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    interface ThrowingWork {
        void run() throws Exception;
    }

    private void assertClosedWithoutRestock(Paid p) {
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(2);
        assertThat(checks(p)).containsExactly("PENDING");
    }

    String status(Paid p) {
        return jdbc.queryForObject("select status from orders where order_no = ?", String.class, p.orderNo());
    }

    int stock(long productId) {
        return jdbc.queryForObject("select quantity from stock where product_id = ?", Integer.class, productId);
    }

    long balance(Paid p) {
        return pointService.balance(p.userId());
    }

    long reversed(Paid p) {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from point_histories"
                + " where order_no = ? and type = 'EARN_REVERSAL'", Long.class, p.orderNo());
    }

    List<String> checks(Paid p) {
        return jdbc.queryForList("select status from stock_checks where order_no = ?", String.class, p.orderNo());
    }

    private long checkId(Paid p) {
        return jdbc.queryForObject("select id from stock_checks where order_no = ?", Long.class, p.orderNo());
    }

    private String decidedBy(Paid p) {
        return jdbc.queryForObject("select decided_by from stock_checks where order_no = ?", String.class, p.orderNo());
    }

    private void age(Paid p, int hours) {
        jdbc.update("update stock_checks set created_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(hours), p.orderNo());
    }

    boolean violates(Invariant invariant, String orderNo) {
        return new IntegrityCheckService(jdbc, 0).samples(invariant, java.time.Duration.ofSeconds(-60), 100)
                .contains(orderNo);
    }

    static String codeOf(Supplier<?> work) {
        try {
            return "성공 " + work.get();
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }
}
