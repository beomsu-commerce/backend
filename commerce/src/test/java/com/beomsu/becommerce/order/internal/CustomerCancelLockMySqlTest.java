package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-098 에서 실제 잠금이 필요한 것: 마감, 배치, 재요청이 겹치는 순서와 잠금 대기 초과(1205). 먼저 잠근 쪽은 트랜잭션
 * 안의 point 호출에서 멈춰 세우고, 뒤에 온 쪽이 끝나지 않는 것을 확인한 다음 풀어 준다.
 */
@Tag("integration")
@SpringBootTest
class CustomerCancelLockMySqlTest extends StockReservationTestSupport {

    private static final int LOCK_WAIT_SECONDS = 3;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CustomerCancelLock");
        registry.add("spring.datasource.hikari.connection-init-sql",
                () -> "SET SESSION innodb_lock_wait_timeout = " + LOCK_WAIT_SECONDS);
    }

    @MockitoBean
    ResilientPgClient pgClient;

    @MockitoSpyBean
    PointService pointService;

    @Autowired CancelService cancelService;
    @Autowired CustomerCancelAdminService adminService;
    @Autowired DataSource dataSource;

    private final LedgerPgStub pg = new LedgerPgStub();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final long userId = user();
    private final String key = UUID.randomUUID().toString();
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

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("배치가 먼저 잠금: 배치의 정산만 남고, 기다린 마감은 409")
    void batchLocksFirst() throws Exception {
        interruptedCancel(10_000);
        Gate gate = holdReverseEarn();
        CompletableFuture<Void> batch = async(() -> cancelService.settleOverdue(100));
        gate.awaitEntered();

        CompletableFuture<?> close = async(() -> adminService.close(rowId(), "확인", "admin1"));
        assertStillWaiting(close);
        gate.release();
        batch.get(30, TimeUnit.SECONDS);

        assertThatThrownBy(() -> close.get(30, TimeUnit.SECONDS)).cause()
                .isInstanceOfSatisfying(OrderException.class,
                        e -> assertThat(e.code()).isEqualTo("CUSTOMER_CANCEL_ALREADY_FINISHED"));
        assertThat(row("status")).isEqualTo("SETTLED");
        assertThat(row("closed_by")).isNull();
        assertThat(stock(productId)).isEqualTo(1);
        assertThat(reversed()).isEqualTo(100);
    }

    @Test
    @DisplayName("마감이 먼저 잠금: 관리자, 사유, 시각이 남고, 기다린 배치는 정산하지 않으며 다시 집지 않음")
    void closeLocksFirst() throws Exception {
        interruptedCancel(10_000);
        Gate gate = holdUnreversedEarn();
        CompletableFuture<?> close = async(() -> adminService.close(rowId(), "적립 오류", "admin1"));
        gate.awaitEntered();

        CompletableFuture<Void> batch = async(() -> cancelService.settleOverdue(100));
        assertStillWaiting(batch);
        gate.release();
        close.get(30, TimeUnit.SECONDS);
        batch.get(30, TimeUnit.SECONDS);
        makeDue();
        cancelService.settleOverdue(100);

        assertThat(row("status")).isEqualTo("CLOSED_BY_OPERATOR");
        assertThat(row("closed_by")).isEqualTo("admin1");
        assertThat(row("close_reason")).isEqualTo("적립 오류");
        assertThat(row("closed_at")).isNotNull();
        assertThat(stock(productId)).as("사람이 확인").isZero();
        assertThat(reversed()).isZero();
        // 끊긴 첫 정산 한 번뿐
        verify(pointService, times(1)).reverseEarn(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("두 운영자가 동시에 마감: 처음 사람의 기록이 남고 뒤의 사람은 409")
    void twoOperators() throws Exception {
        interruptedCancel(3_000);
        Gate gate = holdUnreversedEarn();
        CompletableFuture<?> first = async(() -> adminService.close(rowId(), "첫 사유", "admin1"));
        gate.awaitEntered();

        CompletableFuture<?> second = async(() -> adminService.close(rowId(), "둘째 사유", "admin2"));
        assertStillWaiting(second);
        gate.release();
        first.get(30, TimeUnit.SECONDS);

        assertThatThrownBy(() -> second.get(30, TimeUnit.SECONDS)).cause()
                .isInstanceOfSatisfying(OrderException.class,
                        e -> assertThat(e.code()).isEqualTo("CUSTOMER_CANCEL_ALREADY_FINISHED"));
        assertThat(row("closed_by")).isEqualTo("admin1");
        assertThat(row("close_reason")).isEqualTo("첫 사유");
    }

    @Test
    @DisplayName("마감은 주문을 먼저 잠금: 주문이 잠겨 있는 동안 취소 행은 잠기지 않음")
    void closeLocksOrderBeforeRow() throws Exception {
        interruptedCancel(3_000);
        long id = rowId();
        CompletableFuture<?> close;
        try (Connection holder = dataSource.getConnection(); Connection probe = dataSource.getConnection()) {
            lock(holder, "SELECT * FROM orders WHERE order_no = '" + orderNo + "'");
            close = async(() -> adminService.close(id, "확인", "admin1"));
            assertStillWaiting(close);

            // 주문보다 행을 먼저 잠갔으면 여기서 실패한다
            lock(probe, "SELECT * FROM customer_cancels WHERE id = " + id, "NOWAIT");

            unlock(probe);
            unlock(holder);
        }
        close.get(30, TimeUnit.SECONDS);
        assertThat(row("status")).isEqualTo("CLOSED_BY_OPERATOR");
    }

    @Test
    @DisplayName("재요청과 배치가 동시에: 정산은 한 번이고 재요청은 그 결과를 받음")
    void retryAndBatch() throws Exception {
        interruptedCancel(10_000);
        Gate gate = holdReverseEarn();
        CompletableFuture<Void> batch = async(() -> cancelService.settleOverdue(100));
        gate.awaitEntered();

        CompletableFuture<CancelResult> retry = CompletableFuture.supplyAsync(() -> cancel(10_000), pool);
        assertStillWaiting(retry);
        gate.release();
        batch.get(30, TimeUnit.SECONDS);

        assertThat(retry.get(30, TimeUnit.SECONDS).refundedCard()).isEqualTo(10_000);
        assertThat(row("status")).isEqualTo("SETTLED");
        assertThat(stock(productId)).isEqualTo(1);
        assertThat(reversed()).isEqualTo(100);
        assertThat(pg.cancelCalls()).hasSize(1);
    }

    @Test
    @DisplayName("정산의 실제 1205: 다시 돌지 않고 202, 잠금이 풀린 뒤 배치가 마침")
    void settleLockWaitTimeout() throws Exception {
        try (Connection holder = dataSource.getConnection()) {
            pg.beforeNextCancel(() -> lock(holder, "SELECT * FROM point_accounts WHERE user_id = " + userId));

            assertThatThrownBy(() -> cancel(3_000)).isInstanceOf(CancelPendingException.class);

            verify(pointService, times(1)).reverseEarn(anyLong(), anyLong(), anyString());
            assertThat(row("status")).isEqualTo("SETTLING");
            unlock(holder);
        }
        makeDue();
        cancelService.settleOverdue(100);

        assertThat(row("status")).isEqualTo("SETTLED");
        assertThat(reversed()).isEqualTo(30);
        assertThat(pg.cancelCalls()).hasSize(1);
    }

    @Test
    @DisplayName("장부 반영의 실제 1205: 반영만 다시 해 성공하고 행은 하나, PG 호출 한 번")
    void ledgerLockWaitTimeout() throws Exception {
        AtomicBoolean released = new AtomicBoolean();
        long started;
        CancelResult result;
        try (Connection holder = dataSource.getConnection()) {
            pg.beforeNextCancel(() -> {
                lock(holder, "SELECT * FROM payments WHERE payment_key = '" + paymentKey + "'");
                // 첫 시도는 대기 시간을 넘기고, 다시 한 시도가 도는 동안 푼다
                CompletableFuture.delayedExecutor(LOCK_WAIT_SECONDS * 1_500L, TimeUnit.MILLISECONDS, pool)
                        .execute(() -> {
                            unlock(holder);
                            released.set(true);
                        });
            });
            started = System.nanoTime();

            result = cancel(3_000);
        }

        assertThat(released).isTrue();
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isGreaterThanOrEqualTo(LOCK_WAIT_SECONDS);
        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertThat(row("status")).isEqualTo("SETTLED");
        assertThat(pg.cancelCalls()).hasSize(1);
    }

    private CancelResult cancel(long amount) {
        return cancelService.cancel(orderNo, amount, "취소", userId, key);
    }

    /** 카드는 환불되고 정산이 남은 취소를 만들고, 배치가 바로 집게 한다. */
    private void interruptedCancel(long amount) {
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(i -> {
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("정산 중단");
            }
            return i.callRealMethod();
        }).when(spy()).reverseEarn(anyLong(), anyLong(), anyString());
        assertThatThrownBy(() -> cancel(amount)).isInstanceOf(CancelPendingException.class);
        makeDue();
    }

    private Gate holdReverseEarn() {
        Gate gate = new Gate();
        doAnswer(i -> {
            gate.hold();
            return i.callRealMethod();
        }).when(spy()).reverseEarn(anyLong(), anyLong(), anyString());
        return gate;
    }

    private Gate holdUnreversedEarn() {
        Gate gate = new Gate();
        doAnswer(i -> {
            gate.hold();
            return i.callRealMethod();
        }).when(spy()).unreversedEarn(anyString());
        return gate;
    }

    private PointService spy() {
        return AopTestUtils.getUltimateTargetObject(pointService);
    }

    /** 처음 부른 쪽만 멈춘다. */
    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);

        void hold() {
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                await(released);
            }
        }

        void awaitEntered() {
            await(entered);
        }

        void release() {
            released.countDown();
        }

        private static void await(CountDownLatch latch) {
            try {
                assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private CompletableFuture<Void> async(Runnable work) {
        return CompletableFuture.runAsync(work, pool);
    }

    private static void assertStillWaiting(CompletableFuture<?> work) {
        assertThatThrownBy(() -> work.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    private static void lock(Connection connection, String select) {
        lock(connection, select, "");
    }

    private static void lock(Connection connection, String select, String option) {
        try (Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.executeQuery(select + " FOR UPDATE " + option).close();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void unlock(Connection connection) {
        try {
            connection.rollback();
            connection.setAutoCommit(true);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void makeDue() {
        jdbc.update("update customer_cancels set next_retry_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(1), orderNo);
    }

    private long rowId() {
        return jdbc.queryForObject("select id from customer_cancels where order_no = ?", Long.class, orderNo);
    }

    private Object row(String column) {
        return jdbc.queryForMap("select " + column + " as v from customer_cancels where order_no = ?", orderNo).get("v");
    }

    private long reversed() {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from point_histories"
                + " where order_no = ? and type = 'EARN_REVERSAL'", Long.class, orderNo);
    }
}
