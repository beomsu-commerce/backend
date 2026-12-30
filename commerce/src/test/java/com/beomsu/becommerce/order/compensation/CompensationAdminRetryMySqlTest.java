package com.beomsu.becommerce.order.compensation;

import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.pg.FakePgClient;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.shared.DomainException;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 보상 태스크 수동 재시도(#566)를 실 MySQL 로 본다. 부분 취소로 끝난 태스크는 결제에 잔액이 남아, 다시 열리면
 * 취소가 다음 순번(새 PG 멱등키)으로 한 번 더 나간다. 동시 재시도와 배치 겹침은 행 잠금이 가른다.
 */
@Tag("integration")
@SpringBootTest
class CompensationAdminRetryMySqlTest {

    private static final long APPROVED = 10_000;
    private static final long CANCEL = 4_000;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CompensationAdminRetry");
        // 락 대기 상한(기본 50초)을 줄여 시간 초과 응답을 본다
        registry.add("spring.datasource.hikari.connection-init-sql",
                () -> "SET SESSION innodb_lock_wait_timeout = 3");
    }

    @Autowired CompensationAdminService adminService;
    @Autowired CompensationService compensationService;
    @Autowired CompensationExecutor executor;
    @Autowired PaymentRepository paymentRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @MockitoSpyBean FakePgClient fakePg;

    /** PG 호출에서 일부러 멈추는 스레드가 있어 공용 풀을 쓰지 않는다(코어가 적으면 두 번째 작업이 시작하지 못한다). */
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("부분 취소로 끝난(DONE) 태스크 재시도는 409 코드로 거절되고 환불이 더 나가지 않는다")
    void retryOfDonePartialCancelDoesNotRefundAgain() {
        String orderNo = paidOrder();
        long taskId = task(orderNo);
        executor.attempt(taskId);
        assertThat(statusOf(taskId)).isEqualTo("DONE");

        assertThat(retry(taskId)).isEqualTo("INVALID_STATE_TRANSITION");

        assertRefundedOnce(orderNo);
        assertThat(statusOf(taskId)).isEqualTo("DONE");
    }

    @Test
    @DisplayName("FAILED 태스크를 동시에 재시도하면 하나만 통과하고 환불은 한 번이다")
    void concurrentRetriesPassOnlyOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            String orderNo = paidOrder();
            long taskId = failedTask(orderNo);
            onCancel(orderNo, invocation -> {
                Thread.sleep(100);
                return invocation.callRealMethod();
            });
            CountDownLatch start = new CountDownLatch(1);
            var first = CompletableFuture.supplyAsync(() -> retryAfter(start, taskId), pool);
            var second = CompletableFuture.supplyAsync(() -> retryAfter(start, taskId), pool);
            start.countDown();

            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .as("round %d", round)
                    .containsExactlyInAnyOrder("true", "INVALID_STATE_TRANSITION");
            assertRefundedOnce(orderNo);
        }
    }

    @Test
    @DisplayName("재시도가 PG 응답을 기다리는 동안 배치가 돌아도 같은 태스크를 다시 보내지 않는다")
    void batchSkipsTaskHeldByRetry() throws Exception {
        String orderNo = paidOrder();
        long taskId = failedTask(orderNo);
        CountDownLatch inPg = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onCancel(orderNo, blockedUntil(inPg, release));

        var retrying = CompletableFuture.supplyAsync(() -> retry(taskId), pool);
        try {
            assertThat(inPg.await(10, TimeUnit.SECONDS)).isTrue();
            // 기다리는 구현이면 여기서 시간 초과가 난다
            CompletableFuture.runAsync(compensationService::processPending, pool).get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }

        assertThat(retrying.get(30, TimeUnit.SECONDS)).isEqualTo("true");
        assertRefundedOnce(orderNo);
    }

    @Test
    @DisplayName("배치가 처리 중인 PENDING 태스크 재시도는 기다리지 않고 거절한다")
    void retryRejectsTaskHeldByBatch() throws Exception {
        String orderNo = paidOrder();
        long taskId = task(orderNo);
        CountDownLatch inPg = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onCancel(orderNo, blockedUntil(inPg, release));

        var batch = CompletableFuture.runAsync(() -> executor.attempt(taskId), pool);
        try {
            assertThat(inPg.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(CompletableFuture.supplyAsync(() -> retry(taskId)).get(10, TimeUnit.SECONDS))
                    .isEqualTo("INVALID_STATE_TRANSITION");
        } finally {
            release.countDown();
        }

        batch.get(30, TimeUnit.SECONDS);
        assertRefundedOnce(orderNo);
        assertThat(statusOf(taskId)).isEqualTo("DONE");
    }

    @Test
    @DisplayName("재무장 직후 다른 트랜잭션이 행을 잠깐 쥐어도 수동 재시도의 시도는 건너뛰지 않는다")
    void manualAttemptWaitsForShortLock() throws Exception {
        String orderNo = paidOrder();
        long taskId = task(orderNo);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var holder = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            jdbc.queryForObject("select id from compensation_tasks where id = ? for update", Long.class, taskId);
            locked.countDown();
            await(release);
        }), pool);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        var attempting = CompletableFuture.runAsync(() -> executor.attemptWaiting(taskId), pool);
        Thread.sleep(500);
        assertThat(attempting).as("잠금이 풀리기를 기다린다").isNotDone();
        release.countDown();

        holder.get(10, TimeUnit.SECONDS);
        attempting.get(30, TimeUnit.SECONDS);
        assertThat(statusOf(taskId)).isEqualTo("DONE");
        assertRefundedOnce(orderNo);
    }

    @Test
    @DisplayName("재시도가 행 잠금을 락 대기 상한까지 못 얻으면 INVALID_STATE_TRANSITION 으로 거절한다(#572)")
    void retryRejectsWhenLockWaitTimesOut() throws Exception {
        String orderNo = paidOrder();
        long taskId = failedTask(orderNo);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var holder = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            jdbc.queryForObject("select id from compensation_tasks where id = ? for update", Long.class, taskId);
            locked.countDown();
            await(release);
        }), pool);
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        try {
            assertThat(CompletableFuture.supplyAsync(() -> retry(taskId), pool).get(20, TimeUnit.SECONDS))
                    .isEqualTo("INVALID_STATE_TRANSITION");
        } finally {
            release.countDown();
        }

        holder.get(10, TimeUnit.SECONDS);
        assertThat(statusOf(taskId)).isEqualTo("FAILED");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Answer<Object> blockedUntil(CountDownLatch entered, CountDownLatch release) {
        return invocation -> {
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        };
    }

    private void onCancel(String orderNo, Answer<Object> answer) {
        doAnswer(answer).when(fakePg).cancel(argThat(command -> isFor(command, orderNo)));
    }

    private static boolean isFor(PgCancelCommand command, String orderNo) {
        return command != null && command.paymentKey().equals("pk-" + orderNo);
    }

    private String paidOrder() {
        String orderNo = "cmp-" + UUID.randomUUID();
        Payment payment = Payment.initiate(orderNo, Money.krw(APPROVED));
        payment.startApproval("pk-" + orderNo);
        payment.approve("CARD");
        paymentRepository.saveAndFlush(payment);
        return orderNo;
    }

    private long task(String orderNo) {
        compensationService.enqueueNetworkCancel(orderNo, CANCEL, "부분 취소");
        return jdbc.queryForObject("select id from compensation_tasks where order_no = ?", Long.class, orderNo);
    }

    private long failedTask(String orderNo) {
        long id = task(orderNo);
        jdbc.update("update compensation_tasks set status = 'FAILED', retry_count = max_retries where id = ?", id);
        return id;
    }

    /** 성공하면 {@code retried} 값, 거절되면 에러 코드. */
    private String retry(long taskId) {
        try {
            return String.valueOf(adminService.retry(taskId));
        } catch (DomainException e) {
            return e.code();
        }
    }

    private String retryAfter(CountDownLatch start, long taskId) {
        try {
            start.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return retry(taskId);
    }

    private void assertRefundedOnce(String orderNo) {
        verify(fakePg, times(1)).cancel(argThat(command -> isFor(command, orderNo)));
        assertThat(jdbc.queryForObject("select balance_amount from payments where order_no = ?", Long.class, orderNo))
                .isEqualTo(APPROVED - CANCEL);
        assertThat(jdbc.queryForObject("select cancel_count from payments where order_no = ?", Integer.class, orderNo))
                .isEqualTo(1);
    }

    private String statusOf(long taskId) {
        return jdbc.queryForObject("select status from compensation_tasks where id = ?", String.class, taskId);
    }
}
