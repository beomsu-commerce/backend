package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.idempotency.IdempotencyException;
import com.beomsu.becommerce.order.recovery.ForceCancelDelivery;
import com.beomsu.becommerce.order.web.CancelController;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelService;
import com.beomsu.becommerce.order.internal.CustomerCancelAdminService.Decision;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.LedgerPgStub.Fault;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.reconciliation.integrity.IntegrityCheckService;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.shared.AppClock;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * ADR-098 7절의 검증 표. H2(기본 스위트)와 실 MySQL(통합) 두 곳에서 같은 시나리오를 돌린다. 실제 잠금이 필요한 것은
 * {@code CustomerCancelLockMySqlTest} 에 있다.
 *
 * <p>정산을 끊을 때는 정산 트랜잭션 안의 적립 회수에서 예외를 낸다. PG 취소와 장부 반영은 이미 커밋돼 있다.
 */
abstract class CustomerCancelSettlementScenarios {

    static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void hold() {
            entered.countDown();
            await(release);
        }
    }

    /** 앞 요청의 장부 반영을 넘겨받은 요청의 어느 지점에 끼워 넣나. */
    enum Injection {
        /** 키를 조회해 행이 없다고 본 뒤, PG 전 확인 트랜잭션에 들어가기 전 */
        BEFORE_CHECK_TX,
        /** 확인 트랜잭션 안에서 순번을 읽은 뒤, 취소 행을 읽기 전 */
        BETWEEN_SEQ_AND_ROWS,
        /** 취소 행을 읽은 뒤. 순번과 행을 읽는 순서가 뒤집히면 여기가 두 읽기 사이가 된다 */
        AFTER_ROWS
    }

    @Autowired OrderRepository orders;
    @Autowired CheckoutTx checkoutTx;
    @Autowired CancelService cancelService;
    @Autowired CancelController controller;
    @Autowired CustomerCancelAdminService adminService;
    @Autowired CustomerCancelRepository customerCancels;
    @Autowired OrderQueryService orderQueryService;
    @Autowired ForceCancelService forceCancelService;
    @Autowired ForceCancelOrderTx forceCancelOrderTx;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired EntityManager entityManager;
    @Autowired OrderAfterForceCancelScenarios.Probe probe;
    @Autowired WalletService walletService;
    @MockitoSpyBean CancelTx cancelTx;
    @MockitoSpyBean PaymentService paymentService;
    @MockitoSpyBean PointService pointService;

    private final ExecutorService pool = Executors.newCachedThreadPool();

    /** 재고 {@code quantity} 인 10,000원 상품. */
    abstract long product(int quantity);

    abstract long user();

    abstract LedgerPgStub pg();

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
        pg().clearFaults();
    }

    // ---- 끊긴 정산을 잇기 ----

    @ParameterizedTest(name = "{0}원")
    @CsvSource({"3000, PAID, 2", "10000, CANCELED, 3"})
    @DisplayName("정산이 끊긴 취소는 202 이고, 같은 키의 재요청이 환불 없이 마치며 처음 취소의 결과를 받음")
    void retryWithSameKeyFinishes(long amount, String status, int stockAfter) {
        Paid p = paid(10_000, 0);
        String key = key();
        failSettleOnce(new IllegalStateException("정산 중단"));

        assertPending(() -> http(p, key, amount));
        assertThat(rowStatus(p)).containsExactly("SETTLING");
        assertThat(idempotencyRecords(key)).as("202 는 저장하지 않음").isZero();

        CancelResult result = http(p, key, amount);

        assertThat(result.refundedCard()).isEqualTo(amount);
        assertRefundedOnce(p, amount);
        assertThat(status(p)).isEqualTo(status);
        assertThat(stock(p.productId())).isEqualTo(stockAfter);
        assertThat(reversed(p)).isEqualTo(amount / 100);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
    }

    @Test
    @DisplayName("장부 반영 직후 멈춘 취소는 고객의 재요청 없이 배치가 마치고, 1분이 안 된 행은 건드리지 않음")
    void batchFinishes() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 10_000));

        cancelService.settleOverdue(100);
        assertThat(rowStatus(p)).containsExactly("SETTLING");

        makeDue(p);
        cancelService.settleOverdue(100);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertRefundedOnce(p, 10_000);
    }

    @Test
    @DisplayName("202 뒤 배치가 마치고 같은 키로 다시 보내면 최종 결과")
    void sameKeyAfterBatch() {
        Paid p = paid(10_000, 0);
        String key = key();
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key, 3_000));
        makeDue(p);
        cancelService.settleOverdue(100);

        CancelResult result = http(p, key, 3_000);

        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("끝난 취소를 같은 키로 다시: PG 호출 없이 처음 결과. 멱등 기록을 지운 뒤에도 같고, 금액이 다르면 422")
    void replayAfterSettled() {
        Paid p = paid(10_000, 0);
        String key = key();
        CancelResult first = http(p, key, 3_000);
        int calls = pgCalls(p).size();

        assertThat(http(p, key, 3_000)).isEqualTo(first);
        jdbc.update("delete from idempotency_keys where idempotency_key = ?", key);
        assertThat(http(p, key, 3_000)).isEqualTo(first);
        jdbc.update("delete from idempotency_keys where idempotency_key = ?", key);
        assertThatThrownBy(() -> http(p, key, 4_000)).isInstanceOfSatisfying(IdempotencyException.class,
                e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED"));

        assertThat(pgCalls(p)).hasSize(calls);
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("다른 키로 다시, 행이 SETTLING: 409, 환불 한 번, 앞 정산은 끝남")
    void otherKeyWhileSettling() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 3_000));

        assertCode(() -> http(p, key(), 3_000), "CANCEL_IN_PROGRESS");

        assertRefundedOnce(p, 3_000);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(reversed(p)).isEqualTo(30);
    }

    @ParameterizedTest(name = "포인트 {0}, 월렛 {1}")
    @CsvSource({"3000, 0", "0, 3000", "2000, 1000"})
    @DisplayName("카드 몫 없는 취소: 정산 커밋 뒤 응답 저장 전에 끊기고 같은 키로 다시 보내도 환불은 한 번")
    void cardlessReplay(long point, long wallet) {
        Paid p = paidWith(point == 0 ? 0 : point, wallet, 10_000 - point - wallet);
        String key = key();
        long amount = point + wallet;
        // 정산은 커밋됐고 멱등 응답은 남지 않은 상태
        CancelResult first = cancelService.cancel(p.orderNo(), amount, "변심", p.userId(), key);

        CancelResult again = http(p, key, amount);

        assertThat(again).isEqualTo(first);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(refunds("point_histories", p)).containsExactlyElementsOf(point == 0 ? List.of() : List.of(point));
        assertThat(refunds("wallet_transactions", p)).containsExactlyElementsOf(wallet == 0 ? List.of() : List.of(wallet));
    }

    @Test
    @DisplayName("다른 주문이나 다른 사용자가 같은 키를 쓰면 422 이고 앞 취소는 그대로")
    void sameKeyFromAnotherOrderOrUser() {
        Paid p = paid(10_000, 0);
        Paid other = paid(10_000, 0);
        String key = key();
        http(p, key, 3_000);

        assertReused(() -> controller.cancel(other.orderNo(), key, new CancelController.CancelRequest(3_000, "변심"),
                () -> String.valueOf(other.userId())));
        assertReused(() -> controller.cancel(p.orderNo(), key, new CancelController.CancelRequest(3_000, "변심"),
                () -> String.valueOf(other.userId())));

        assertRefundedOnce(p, 3_000);
        assertThat(pgCalls(other)).isEmpty();
    }

    @Test
    @DisplayName("남의 주문의 SETTLING 은 건드리지 않고 소유자 확인에서 거절")
    void anotherUserCannotFinish() {
        Paid p = paid(10_000, 0);
        String key = key();
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key, 3_000));

        assertCode(() -> cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId() + 999, key), "ORDER_FORBIDDEN");

        assertThat(rowStatus(p)).containsExactly("SETTLING");
    }

    @Test
    @DisplayName("정산이 교착으로 롤백된 사이 온 다른 취소는 앞 정산을 마치고 409. 다시 돈 앞 요청은 저장된 결과를 받음")
    void otherRequestDuringDeadlockedSettle() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        AtomicInteger reversals = new AtomicInteger();
        AtomicReference<String> rejected = new AtomicReference<>();
        doAnswer(i -> {
            if (reversals.incrementAndGet() == 1) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        done(async(() -> assertThatThrownBy(() ->
                                cancelService.cancel(l.orderNo(), 10_000, "나머지", l.userId(), key()))
                                .satisfies(e -> rejected.set(((OrderException) e).code()))));
                    }
                });
                throw new CannotAcquireLockException("교착");
            }
            return i.callRealMethod();
        }).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());

        CancelResult line = cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key());

        assertThat(rejected).hasValue("CANCEL_IN_PROGRESS");
        assertThat(line.refundedCard()).isEqualTo(10_000);
        assertThat(stock(l.productId(0))).isEqualTo(3);
        cancelService.cancel(l.orderNo(), 10_000, "나머지", l.userId(), key());
        assertThat(status(l.orderNo())).isEqualTo("CANCELED");
        assertThat(stock(l.productId(0))).isEqualTo(3);
        assertThat(stock(l.productId(1))).isEqualTo(3);
        assertThat(ledgerRefunded(l.orderNo())).isEqualTo(20_000);
    }

    // ---- 앞 요청이 늦게 반영하는 경우 ----

    @ParameterizedTest(name = "{0}원, {1}")
    @CsvSource({
            "3000, BEFORE_CHECK_TX", "3000, BETWEEN_SEQ_AND_ROWS", "3000, AFTER_ROWS",
            "10000, BEFORE_CHECK_TX", "10000, BETWEEN_SEQ_AND_ROWS", "10000, AFTER_ROWS"})
    @DisplayName("처리권을 넘겨받은 요청이 키를 조회한 뒤 앞 요청이 반영함: PG 멱등키 하나, 장부 한 번, 처음 결과")
    void takeoverWhileOriginalCommits(long amount, Injection at) {
        Paid p = paid(10_000, 0);
        String key = key();
        AtomicReference<CancelResult> first = new AtomicReference<>();
        // 앞 요청은 끼워 넣는 지점에서 끝까지 돈다. 앞 요청은 PG 에 보내기 전에 행을 남기므로(ADR-099), 넘겨받은 요청이
        // 행을 못 본 채 확인까지 가려면 앞 요청의 행이 넘겨받은 요청의 조회 뒤에 생겨야 한다
        Runnable runOriginal = () -> done(async(() ->
                first.set(cancelService.cancel(p.orderNo(), amount, "변심", p.userId(), key))));
        // 첫 번째 호출은 넘겨받은 요청, 두 번째가 앞 요청이다
        AtomicInteger calls = new AtomicInteger();
        if (at == Injection.BEFORE_CHECK_TX) {
            doAnswer(i -> {
                if (calls.incrementAndGet() == 1) {
                    runOriginal.run();
                }
                return i.callRealMethod();
            }).when(AopTestUtils.<PaymentService>getUltimateTargetObject(paymentService))
                    .cancelByOrderNo(anyString(), any(), anyString(), any());
        } else {
            doAnswer(i -> {
                boolean takenOver = calls.incrementAndGet() == 1;
                if (takenOver && at == Injection.BETWEEN_SEQ_AND_ROWS) {
                    runOriginal.run();
                }
                Object result = i.callRealMethod();
                if (takenOver && at == Injection.AFTER_ROWS) {
                    runOriginal.run();
                }
                return result;
            }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx))
                    .checkBeforeSend(anyString(), any(), anyInt());
        }

        CancelResult taken = cancelService.cancel(p.orderNo(), amount, "변심", p.userId(), key);

        assertThat(taken).isEqualTo(first.get());
        assertThat(pgCalls(p).stream().map(PgCancelCommand::idempotencyKey).distinct()).as("PG 멱등키").hasSize(1);
        assertThat(pgCalls(p)).hasSize(1);
        assertRefundedOnce(p, amount);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
    }

    @Test
    @DisplayName("PG 전 확인은 셋을 따로 거절함: 자기 키의 행, SETTLING, 행 수나 순번의 변화")
    void checksBeforeSend() {
        Paid p = paid(10_000, 0);
        CancelTx.Plan plan = cancelTx.plan(p.orderNo(), 3_000, p.userId());
        check(p, plan, plan.cancelSeq());

        assertCode(() -> check(p, plan, plan.cancelSeq() + 1), "CANCEL_STATE_MISMATCH");

        failSettleOnce(new IllegalStateException("정산 중단"));
        String key = key();
        assertPending(() -> http(p, key, 2_000));
        CancelRequestRef recorded = CancelRequestRef.ofAmount(key, 2_000);
        assertCode(() -> check(p, seeing(plan.forRequest(recorded), 1), plan.cancelSeq()), "CANCEL_IN_PROGRESS");
        assertCode(() -> check(p, seeing(plan, 1), plan.cancelSeq()), "CANCEL_IN_PROGRESS");
        makeDue(p);
        cancelService.settleOverdue(100);
        assertCode(() -> check(p, plan, plan.cancelSeq()), "CANCEL_STATE_MISMATCH");
        assertCode(() -> check(p, seeing(plan.forRequest(recorded), 1), plan.cancelSeq()), "CANCEL_IN_PROGRESS");
    }

    @Test
    @DisplayName("계획 뒤 다른 취소가 끝나면 PG에 보내지 않고 409")
    void anotherCancelAfterPlan() {
        Paid p = paidWith(2_000, 0, 8_000);
        doAnswer(i -> {
            done(async(() -> cancelService.cancel(p.orderNo(), 1_000, "포인트만", p.userId(), key())));
            return i.callRealMethod();
        }).when(AopTestUtils.<PaymentService>getUltimateTargetObject(paymentService))
                .cancelByOrderNo(anyString(), any(), anyString(), any());

        assertCode(() -> http(p, key(), 5_000), "CANCEL_STATE_MISMATCH");

        assertThat(pgCalls(p)).isEmpty();
        assertThat(refunds("point_histories", p)).containsExactly(1_000L);
    }

    @Test
    @DisplayName("SETTLING 이 있으면 계획부터 거절. 그사이 정산돼도 옛 상태로 PG에 보내지 않음")
    void planRejectsWhileSettling() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 3_000));

        assertCode(() -> cancelTx.plan(p.orderNo(), 2_000, p.userId()), "CANCEL_IN_PROGRESS");
        assertCode(() -> cancelTx.planLine(p.orderNo(), itemId(p.orderNo(), p.productId()), p.userId(),
                LineCancelCalculator.BelowMinimumPolicy.KEEP), "CANCEL_IN_PROGRESS");

        assertThat(pgCalls(p)).hasSize(1);
    }

    @Test
    @DisplayName("줄 취소를 PG 전에 거절하면 진행 표식을 풂")
    void rejectedLineCancelReleasesClaim() {
        Lines l = lines(2_000, 18_000, 10_000, 10_000);
        doAnswer(i -> {
            done(async(() -> cancelService.cancel(l.orderNo(), 1_000, "포인트만", l.userId(), key())));
            return i.callRealMethod();
        }).when(AopTestUtils.<PaymentService>getUltimateTargetObject(paymentService))
                .cancelByOrderNo(anyString(), any(), anyString(), any());

        assertCode(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()),
                "CANCEL_STATE_MISMATCH");

        assertThat(claim(l.orderNo())).isNull();
        assertThat(pgCalls(l.orderNo())).isEmpty();
    }

    @Test
    @DisplayName("같은 키로 다른 줄 둘: 서로 다른 취소로 보고 장부와 PG가 같음")
    void sameKeyDifferentLines() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        String key = key();
        Gate gate = new Gate();
        pg().beforeNextCancel(gate::hold);
        CompletableFuture<Void> first = async(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key));
        await(gate.entered);
        assertCode(() -> cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key), "CANCEL_IN_PROGRESS");
        gate.release.countDown();
        done(first);

        CancelResult second = cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key);

        assertThat(second.fullyCanceled()).isTrue();
        assertThat(pg().refunded(paymentKey(l.orderNo()))).isEqualTo(20_000);
        assertThat(ledgerRefunded(l.orderNo())).isEqualTo(20_000);
        assertThat(pgCalls(l.orderNo()).stream().map(PgCancelCommand::idempotencyKey).distinct()).hasSize(2);
    }

    @Test
    @DisplayName("마지막이 아닌 줄의 카드 환불 중 포인트만 돌려주는 취소(같은 키)가 끝남: 둘 다 한 번씩, 남은 줄도 취소 가능")
    void pointCancelWhileLineIsInPg() {
        Lines l = lines(4_000, 16_000, 10_000, 10_000);
        String key = key();
        Runnable commit = heldCardlessCancel(() -> cancelService.cancel(l.orderNo(), 4_000, "포인트만", l.userId(), key));
        pg().beforeNextCancel(commit);

        CancelResult line = cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key);

        assertThat(line.refundedPoint()).as("먼저 돌아간 포인트는 빼고").isZero();
        assertThat(line.refundedCard()).isEqualTo(6_000);
        assertThat(line.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(stock(l.productId(0))).isEqualTo(3);
        CancelResult rest = cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key());

        assertThat(rest.fullyCanceled()).isTrue();
        assertThat(status(l.orderNo())).isEqualTo("CANCELED");
        assertThat(stock(l.productId(0))).isEqualTo(3);
        assertThat(stock(l.productId(1))).isEqualTo(3);
        assertThat(pg().refunded(paymentKey(l.orderNo()))).isEqualTo(16_000);
        assertThat(ledgerRefunded(l.orderNo())).isEqualTo(16_000);
        assertThat(pointService.refundableAmount(l.orderNo())).isZero();
    }

    @Test
    @DisplayName("줄 취소를 환불 안 됨으로 닫은 사이 다른 줄 취소가 끝나고 성공이 늦게 옴: 잔액이 남은 채 닫히지 않고 SETTLING")
    void lineShortageThatDoesNotAddUp() {
        Lines l = lines(4_000, 19_000, 10_000, 3_000, 10_000);
        pg().beforeNextCancel(() -> {
            jdbc.update("update orders set line_cancel_started_at = null where order_no = ?", l.orderNo());
            jdbc.update("update customer_cancels set status = 'NOT_CANCELED', in_flight_order_no = null"
                    + " where order_no = ?", l.orderNo());
            done(async(() -> cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key())));
        });

        assertPending(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()));

        assertThat(status(l.orderNo())).isEqualTo("PAID");
        assertThat(jdbc.queryForList("select status from customer_cancels where order_no = ? order by id",
                String.class, l.orderNo())).containsExactlyInAnyOrder("SETTLED", "SETTLING");
        assertThat(jdbc.queryForObject("select last_error from customer_cancels where order_no = ? and status = 'SETTLING'",
                String.class, l.orderNo())).isEqualTo("CANCEL_STATE_MISMATCH");
        assertThat(pointService.refundableAmount(l.orderNo())).as("되돌린 정산").isEqualTo(1_000);
    }

    @Test
    @DisplayName("쿠폰 회수로 줄 환불액이 바뀌면 SETTLING 으로 남고 마감할 수 있음")
    void lineRefundChanged() {
        Lines l = couponLines();
        pg().beforeNextCancel(() -> jdbc.update("update orders set coupon_voided = true where order_no = ?", l.orderNo()));

        assertPending(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()));

        assertThat(rowStatus(l.orderNo())).containsExactly("SETTLING");
        var closed = adminService.close(rowId(l.orderNo()), "쿠폰 몫 확인", "admin1");
        assertThat(closed.status()).isEqualTo(CustomerCancelStatus.CLOSED_BY_OPERATOR);
        assertThat(claim(l.orderNo())).isNull();
        assertThat(status(l.orderNo())).isEqualTo("PAID");
    }

    @Test
    @DisplayName("쿠폰 주문의 줄 취소 정산이 끊긴 뒤 배치가 마침: 줄 표시, 재고, 부담분 이벤트가 한 번")
    void couponLineFinishedByBatch() {
        Lines l = couponLines();
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()));
        assertThat(probe.subsidiesOf(l.orderNo())).isEmpty();

        makeDue(l.orderNo());
        cancelService.settleOverdue(100);
        cancelService.settleOverdue(100);

        assertThat(jdbc.queryForObject("select count(*) from order_items where id = ? and canceled_at is not null",
                Integer.class, l.item(0))).isEqualTo(1);
        assertThat(stock(l.productId(0))).isEqualTo(3);
        assertThat(stock(l.productId(1))).isEqualTo(2);
        assertThat(probe.subsidiesOf(l.orderNo())).hasSize(1);
        assertThat(claim(l.orderNo())).isNull();
    }

    @Test
    @DisplayName("10,000원 줄과 0원 줄 가운데 10,000원 줄만 취소: 주문은 PAID, 0원 줄의 재고 그대로")
    void zeroPriceLineStaysOpen() {
        Lines l = lines(0, 10_000, 10_000, 0);

        CancelResult result = cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key());

        assertThat(result.fullyCanceled()).isFalse();
        assertThat(status(l.orderNo())).isEqualTo("PAID");
        assertThat(stock(l.productId(0))).isEqualTo(3);
        assertThat(stock(l.productId(1))).isEqualTo(2);
        assertThat(paidWithoutPayment(l.orderNo())).as("0원 줄만 남은 정상 주문").isFalse();
    }

    @Test
    @DisplayName("정합성 검사는 정산이 빠진 전액 취소와 0원 줄 옆의 줄 취소를 여전히 잡음")
    void integrityStillCatchesInterruptedCancels() {
        Paid full = paid(10_000, 0);
        Lines line = lines(0, 10_000, 10_000, 0);
        // 0원 줄만 남았어도 취소한 줄이 없으면 정상이 아니다
        Lines amount = lines(0, 10_000, 10_000, 0);
        doThrow(new IllegalStateException("정산 중단")).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());

        assertPending(() -> http(full, key(), 10_000));
        assertPending(() -> cancelService.cancelLine(line.orderNo(), line.item(0), "변심", line.userId(), key()));
        assertPending(() -> cancelService.cancel(amount.orderNo(), 10_000, "변심", amount.userId(), key()));

        assertThat(paidWithoutPayment(full.orderNo())).isTrue();
        assertThat(paidWithoutPayment(line.orderNo())).isTrue();
        assertThat(paidWithoutPayment(amount.orderNo())).isTrue();
    }

    @Test
    @DisplayName("남은 줄에 금액이 있는데 결제가 모두 취소된 주문은 취소한 줄이 있어도 잡음")
    void integrityCatchesCanceledLineWithPaidRemainder() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key());
        assertThat(paidWithoutPayment(l.orderNo())).isFalse();

        jdbc.update("update payments set status = 'CANCELED' where order_no = ?", l.orderNo());

        assertThat(paidWithoutPayment(l.orderNo())).isTrue();

        // 취소한 줄이 없으면 남은 금액이 0이어도 잡는다
        Paid p = paid(10_000, 0);
        jdbc.update("update payments set status = 'CANCELED' where order_no = ?", p.orderNo());
        jdbc.update("update order_items set unit_price = 0 where order_id = (select id from orders where order_no = ?)",
                p.orderNo());
        assertThat(paidWithoutPayment(p.orderNo())).isTrue();
    }

    @Test
    @DisplayName("카드 환불 뒤 행 조회까지 실패해도 202 이고 배치가 마침")
    void lookupFailureAfterRefundIsStillPending() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        doThrow(new IllegalStateException("조회 실패")).doCallRealMethod()
                .when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx)).findRecorded(anyString(), anyString());

        assertPending(() -> http(p, key(), 3_000));

        makeDue(p);
        cancelService.settleOverdue(100);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("거절한 줄 취소는 그사이 다른 요청이 세운 진행 표식을 풀지 않음")
    void releaseKeepsAnotherClaim() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        CancelTx.Plan plan = cancelTx.planLine(l.orderNo(), l.item(0), l.userId(),
                LineCancelCalculator.BelowMinimumPolicy.KEEP);
        jdbc.update("update orders set line_cancel_started_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).plusSeconds(1), l.orderNo());

        cancelTx.releaseClaim(l.orderNo(), plan.claimedAt());

        assertThat(claim(l.orderNo())).isNotNull();
    }

    @Test
    @DisplayName("PG를 기다리는 사이 포인트만 환불하는 취소가 끝남: 환불 합계가 결제액을 넘지 않고 결과에 실제 금액")
    void pointCancelWhileAmountIsInPg() {
        Paid p = paidWith(4_000, 0, 6_000);
        Runnable commit = heldCardlessCancel(() ->
                cancelService.cancel(p.orderNo(), 4_000, "포인트만", p.userId(), key()));
        pg().beforeNextCancel(commit);

        CancelResult result = cancelService.cancel(p.orderNo(), 7_000, "변심", p.userId(), key());

        assertThat(result.refundedPoint()).isZero();
        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertThat(refunds("point_histories", p)).containsExactly(4_000L);
        assertThat(ledgerRefunded(p.orderNo())).isEqualTo(3_000);
    }

    /**
     * 카드 몫 없는 취소를 정산 트랜잭션 안(환불 직전)에 멈춰 둔다. 커밋 전이라 뒤의 취소는 그 행을 못 보고 PG 로 간다.
     * ADR-099 뒤로 포인트만 돌려주는 취소가 카드 취소와 겹치는 길은 이 경합뿐이다. 돌려준 값을 부르면 마저 커밋한다.
     */
    private Runnable heldCardlessCancel(Runnable cardless) {
        Gate gate = new Gate();
        AtomicInteger refunds = new AtomicInteger();
        doAnswer(i -> {
            if (refunds.incrementAndGet() == 1) {
                gate.hold();
            }
            return i.callRealMethod();
        }).when(pointService).refund(anyLong(), anyLong(), anyString());
        AtomicReference<CompletableFuture<Void>> running = new AtomicReference<>();
        doAnswer(i -> {
            if (running.get() == null) {
                running.set(async(cardless));
                await(gate.entered);
            }
            return i.callRealMethod();
        }).when(AopTestUtils.<PaymentService>getUltimateTargetObject(paymentService))
                .cancelByOrderNo(anyString(), any(), anyString(), any());
        return () -> {
            gate.release.countDown();
            done(running.get());
        };
    }

    // ---- 강제 취소와 겹침 ----

    @Test
    @DisplayName("강제 취소 뒤 남은 전액의 고객 취소가 끊기고 배치가 마침: 재고가 한 번 돌아옴")
    void fullRestAfterForceCancel() {
        Paid p = paid(10_000, 0);
        deliver(force(p, 2_000));
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 8_000));

        makeDue(p);
        cancelService.settleOverdue(100);
        cancelService.settleOverdue(100);

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(reversed(p)).isEqualTo(100);
    }

    @Test
    @DisplayName("SETTLING 사이에 강제 취소가 주문을 닫음: 정산이 끝나고 적립 회수가 정확함")
    void forceCancelClosesWhileSettling() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 3_000));
        deliver(force(p, 7_000));
        assertThat(status(p)).isEqualTo("CANCELED");

        makeDue(p);
        cancelService.settleOverdue(100);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(stock(p.productId())).isEqualTo(2);
    }

    // ---- 사람의 마감 ----

    @Test
    @DisplayName("이미 CANCELED 인 주문의 SETTLING 마감: 주문과 확인 목록 그대로")
    void closeOnCanceledOrder() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 3_000));
        deliver(force(p, 7_000));

        var closed = adminService.close(rowId(p.orderNo()), "확인", "admin1");

        assertThat(closed.status()).isEqualTo(CustomerCancelStatus.CLOSED_BY_OPERATOR);
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(checks(p)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("포인트 몫이 남은 채 마감하고 고객이 남은 전액을 취소: 포인트 환불 한 번, 주문이 닫힘")
    void closeThenCancelRest() {
        Paid p = paidWith(2_000, 0, 8_000);
        failSettleOnce(new IllegalStateException("정산 중단"));
        String key = key();
        assertPending(() -> http(p, key, 5_000));

        var closed = adminService.close(rowId(p.orderNo()), "포인트 계정 확인", "admin1");
        assertThat(closed.unrecoveredEarn()).isEqualTo(30);
        assertThat(status(p)).isEqualTo("PAID");
        assertCode(() -> http(p, key, 5_000), "CANCEL_CLOSED_BY_OPERATOR");
        http(p, key(), 7_000);

        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(refunds("point_histories", p)).containsExactly(2_000L);
    }

    @Test
    @DisplayName("카드만 쓴 전액 취소를 사람이 마감: 주문이 닫히고 재고 확인 목록에 오름. 재고와 적립은 그대로")
    void closeFullCardCancel() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 10_000));

        var closed = adminService.close(rowId(p.orderNo()), "재고 오류 확인", "admin1");

        assertThat(closed.closedBy()).isEqualTo("admin1");
        assertThat(closed.closeReason()).isEqualTo("재고 오류 확인");
        assertThat(closed.closedAt()).isNotNull();
        assertThat(closed.unrecoveredEarn()).isEqualTo(100);
        assertThat(status(p)).isEqualTo("CANCELED");
        assertThat(checks(p)).containsExactly("PENDING");
        assertThat(stock(p.productId())).isEqualTo(2);
        assertThat(reversed(p)).isZero();
        makeDue(p);
        cancelService.settleOverdue(100);
        assertThat(rowStatus(p)).containsExactly("CLOSED_BY_OPERATOR");

        assertCode(() -> adminService.close(rowId(p.orderNo()), "덮어쓰기", "admin2"), "CUSTOMER_CANCEL_ALREADY_FINISHED");
        assertThat(jdbc.queryForObject("select closed_by from customer_cancels where order_no = ?",
                String.class, p.orderNo())).isEqualTo("admin1");
    }

    @Test
    @DisplayName("사유가 비거나 길면 마감하지 않음. 없는 항목은 404 코드")
    void closeNeedsReason() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new IllegalStateException("정산 중단"));
        assertPending(() -> http(p, key(), 3_000));
        long id = rowId(p.orderNo());

        assertCode(() -> adminService.close(id, "  ", "admin1"), "INVALID_REQUEST");
        assertCode(() -> adminService.close(id, null, "admin1"), "INVALID_REQUEST");
        assertCode(() -> adminService.close(id, "가".repeat(501), "admin1"), "INVALID_REQUEST");
        assertCode(() -> adminService.close(Long.MAX_VALUE, "확인", "admin1"), "CUSTOMER_CANCEL_NOT_FOUND");
        assertThat(rowStatus(p)).containsExactly("SETTLING");
    }

    // ---- 계속 실패, 잠금 ----

    @Test
    @DisplayName("정산이 계속 실패하면 간격을 늘리고, 10분 뒤 정합성 검사에 잡히고, 마감하면 새 취소를 받음")
    void keepsFailing() {
        Paid p = paid(10_000, 0);
        doThrow(new IllegalStateException("계속 실패")).when(pointService).reverseEarn(anyLong(), anyLong(), anyString());
        assertPending(() -> http(p, key(), 3_000));
        makeDue(p);
        cancelService.settleOverdue(100);

        CustomerCancel row = customerCancels.findById(rowId(p.orderNo())).orElseThrow();
        assertThat(row.getRetryCount()).isEqualTo(2);
        assertThat(row.getLastError()).isEqualTo("IllegalStateException");
        assertThat(row.getNextRetryAt()).isAfter(java.time.Instant.now().plusSeconds(90));

        IntegrityCheckService integrity = new IntegrityCheckService(jdbc, 0);
        age(p, 9);
        assertThat(integrity.samples(Invariant.CANCEL_SETTLEMENT_OVERDUE, Duration.ZERO, 100)).doesNotContain(p.orderNo());
        age(p, 11);
        assertThat(integrity.samples(Invariant.CANCEL_SETTLEMENT_OVERDUE, Duration.ZERO, 100)).contains(p.orderNo());
        assertThat(adminService.list(CustomerCancelStatus.SETTLING,
                org.springframework.data.domain.PageRequest.of(0, 100)).getContent())
                .anyMatch(v -> v.orderNo().equals(p.orderNo()) && v.retryCount() == 2);

        adminService.close(row.getId(), "적립 오류", "admin1");
        assertThat(integrity.samples(Invariant.CANCEL_SETTLEMENT_OVERDUE, Duration.ZERO, 100)).doesNotContain(p.orderNo());
        org.mockito.Mockito.reset(AopTestUtils.<PointService>getUltimateTargetObject(pointService));
        assertThat(http(p, key(), 2_000).refundedCard()).isEqualTo(2_000);
    }

    @Test
    @DisplayName("장부 반영에서 잠금 대기 초과: 반영만 다시 하고 행은 하나, PG 호출 한 번")
    void ledgerLockTimeoutRetries() {
        Paid p = paid(10_000, 0);
        failRecordOnce(new PessimisticLockingFailureException("1205"));

        CancelResult result = http(p, key(), 3_000);

        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertThat(pgCalls(p)).hasSize(1);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("장부 반영이 교착으로 다시 돌아도 행은 하나")
    void ledgerDeadlockRetries() {
        Paid p = paid(10_000, 0);
        failRecordOnce(new CannotAcquireLockException("교착"));

        http(p, key(), 3_000);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("정산에서 잠금 대기 초과: 다시 돌지 않고 202, 배치가 마침")
    void settleLockTimeoutGoesToBatch() {
        Paid p = paid(10_000, 0);
        failSettleOnce(new PessimisticLockingFailureException("1205"));

        assertPending(() -> http(p, key(), 3_000));

        verify(pointService, times(1)).reverseEarn(anyLong(), anyLong(), anyString());
        makeDue(p);
        cancelService.settleOverdue(100);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(reversed(p)).isEqualTo(30);
    }

    // ---- 결과를 모르는 취소(ADR-099) ----

    @ParameterizedTest(name = "{0}원")
    @CsvSource({"3000, PAID, 2", "10000, CANCELED, 3"})
    @DisplayName("시간 초과인데 PG 는 환불함: 고객의 재요청 없이 배치가 정산까지 마치고 PG 취소는 한 번")
    void batchConfirmsLostResponse(long amount, String status, int stockAfter) {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        int lookups = pg().lookupCalls();

        assertPaymentCode(() -> http(p, key(), amount), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        assertThat(pg().lookupCalls()).as("방금 결과를 모르게 된 요청은 스스로 조회하지 않음").isEqualTo(lookups);
        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(column(p, "unknown_reason")).containsExactly("CANCEL_OUTCOME_UNKNOWN");
        assertThat(lastCancel(p)).isEqualTo("CHECKING");

        checkDue(p);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(status(p)).isEqualTo(status);
        assertThat(stock(p.productId())).isEqualTo(stockAfter);
        assertThat(reversed(p)).isEqualTo(amount / 100);
        assertRefundedOnce(p, amount);
        assertThat(pgCalls(p)).hasSize(1);
        assertThat(lastCancel(p)).isEqualTo("COMPLETED");
        String marker = column(p, "marker").get(0);
        assertThat(marker).matches("\\[CC-[0-9a-f]{32}]");
        assertThat(pgCalls(p).get(0).reason()).isEqualTo("변심 " + marker);
        assertThat(historyReasons(p)).anyMatch(r -> r.startsWith("변심" + " · PG거래키=")).noneMatch(r -> r.contains("[CC-"));
    }

    @Test
    @DisplayName("사유가 없어도 표식만 보내고, 긴 사유는 PG 에 200자 안으로 잘라 표식을 끝에 둠")
    void markerFitsPgReason() {
        Paid p = paid(10_000, 0);

        cancelService.cancel(p.orderNo(), 1_000, null, p.userId(), key());
        cancelService.cancel(p.orderNo(), 1_000, "가".repeat(390), p.userId(), key());

        List<String> markers = column(p, "marker");
        assertThat(pgCalls(p).get(0).reason()).isEqualTo(markers.get(0));
        assertThat(pgCalls(p).get(1).reason()).hasSize(200).endsWith(" " + markers.get(1));
        assertThat(rowStatus(p)).containsExactly("SETTLED", "SETTLED");
    }

    @Test
    @DisplayName("장부 반영이 세 번 모두 실패: 202, 관리자 목록에 보이고, 표식이 안 보여도 거래키로 배치가 마침")
    void ledgerFailureIsPendingAndConfirmedByTransactionKey() {
        Paid p = paid(10_000, 0);
        pg().rewriteReasons(r -> "바뀐 사유");
        failRecordThreeTimes();
        String key = key();

        assertPending(() -> http(p, key, 3_000));

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(column(p, "unknown_reason")).containsExactly("CANCEL_LEDGER_PENDING");
        assertThat(column(p, "pg_transaction_key")).containsExactly(pg().cancels(paymentKey(p.orderNo())).get(0)
                .transactionKey());
        assertThat(ledgerRefunded(p.orderNo())).isZero();
        assertThat(lastCancel(p)).as("환불은 확정이고 장부 반영만 남음. 202 와 같은 뜻").isEqualTo("PROCESSING");
        assertThat(adminService.list(CustomerCancelStatus.OUTCOME_UNKNOWN, PageRequest.of(0, 1000)).getContent())
                .anyMatch(v -> v.orderNo().equals(p.orderNo()));
        // 조회가 안 돼도 「환불됨, 처리 중」으로 답한다
        pg().lookup(LedgerPgStub.Lookup.CIRCUIT_OPEN);
        assertPending(() -> http(p, key, 3_000));
        pg().lookup(LedgerPgStub.Lookup.NORMAL);

        checkDue(p);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
        assertThat(pgCalls(p)).hasSize(1);
    }

    @Test
    @DisplayName("PG 가 환불했다고 답한 취소는 유예가 지나도록 조회에 안 보여도 환불 안 됨으로 닫지 않음")
    void confirmedRefundIsNotClosedWhileInvisible() {
        Paid p = paid(10_000, 0);
        failRecordThreeTimes();
        assertPending(() -> http(p, key(), 3_000));
        expire(p.orderNo(), 31);

        pg().lookup(LedgerPgStub.Lookup.NOT_YET_VISIBLE);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(lastCancel(p)).isEqualTo("PROCESSING");

        pg().lookup(LedgerPgStub.Lookup.NORMAL);
        checkDue(p);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("보내기 전의 DB 오류는 202 가 아니고 PG 를 부르지 않으며 행이 남지 않음")
    void failureBeforeSendIsNotPending() {
        Paid p = paid(10_000, 0);
        doThrow(new IllegalStateException("행 저장 실패")).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx))
                .recordSending(anyString(), any(), anyLong(), anyInt(), anyString());

        assertThatThrownBy(() -> http(p, key(), 3_000)).isInstanceOf(IllegalStateException.class);

        assertThat(pgCalls(p)).isEmpty();
        assertThat(rowStatus(p)).isEmpty();
    }

    @Test
    @DisplayName("PG 가 처리한 직후 서버가 죽음: 임대 안에는 처리 중, 지나면 배치가 조회해 정산")
    void diesAfterPgRefunded() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.DIE_PROCESSED);
        String key = key();
        assertThatThrownBy(() -> cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), key))
                .isInstanceOf(LedgerPgStub.ServerDied.class);
        assertThat(rowStatus(p)).containsExactly("SENDING");
        assertThat(adminService.list(CustomerCancelStatus.SENDING, PageRequest.of(0, 1000)).getContent())
                .anyMatch(v -> v.orderNo().equals(p.orderNo()));
        int lookups = pg().lookupCalls();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        assertThat(pg().lookupCalls()).as("임대 안에는 조회하지 않음").isEqualTo(lookups);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p)).as("임대 안").containsExactly("SENDING");

        expire(p.orderNo(), 0);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(column(p, "unknown_reason")).containsExactly("NO_RESULT");
        assertRefundedOnce(p, 3_000);
        assertThat(pgCalls(p)).hasSize(1);
    }

    @Test
    @DisplayName("PG 가 처리하기 전에 서버가 죽음: 유예 안에는 그대로, 지나면 환불 안 됨. 취소를 다시 보내지 않음")
    void diesBeforePgRefunded() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.DIE_UNPROCESSED);
        assertThatThrownBy(() -> cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), key()))
                .isInstanceOf(LedgerPgStub.ServerDied.class);

        expire(p.orderNo(), 29);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");

        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("NOT_CANCELED");
        assertThat(lastCancel(p)).isEqualTo("NOT_REFUNDED");
        assertThat(pgCalls(p)).hasSize(1);
        assertThat(http(p, key(), 2_000).refundedCard()).isEqualTo(2_000);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"BEFORE_SEND", "CIRCUIT_OPEN", "REJECT"})
    @DisplayName("보내지 않았거나 PG 가 거절하면 행을 지우고, 다른 금액의 취소가 바로 통과")
    void notSentDoesNotBlock(Fault fault) {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(fault);
        assertThatThrownBy(() -> http(p, key(), 3_000)).isInstanceOf(PaymentException.class);
        assertThat(rowStatus(p)).isEmpty();

        assertThat(http(p, key(), 4_000).refundedCard()).isEqualTo(4_000);

        assertRefundedOnce(p, 4_000);
    }

    @Test
    @DisplayName("배치가 결과 모름으로 넘겨받은 행은 늦게 온 「보내지 않음」으로도 지우지 않음")
    void takenOverRowIsNotDiscarded() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        cancelTx.discardSending(p.orderNo(), rowId(p.orderNo()));

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
    }

    @Test
    @DisplayName("임대가 PG 시간 제한보다 짧게 남으면 보내지 않고 행을 지움")
    void leaseTooShortIsNotSent() {
        Paid p = paid(10_000, 0);
        PaymentService target = AopTestUtils.getUltimateTargetObject(paymentService);
        ReflectionTestUtils.setField(target, "cancelReadTimeout", Duration.ofMinutes(10));
        try {
            assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_CONNECT_FAILED", "모자라");
        } finally {
            ReflectionTestUtils.setField(target, "cancelReadTimeout", Duration.ofSeconds(60));
        }

        assertThat(pgCalls(p)).isEmpty();
        assertThat(rowStatus(p)).isEmpty();
    }

    @Test
    @DisplayName("거절된 줄 취소는 진행 표식도 풀어 다른 줄 취소가 바로 통과")
    void notSentLineCancelReleasesClaim() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        pg().failNextCancel(Fault.REJECT);
        assertThatThrownBy(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()))
                .isInstanceOf(PaymentException.class);
        assertThat(claim(l.orderNo())).isNull();

        cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key());

        assertThat(rowStatus(l.orderNo())).containsExactly("SETTLED");
    }

    @Test
    @DisplayName("결과를 모르는 동안: 다른 키의 취소, 다른 줄 취소, 포인트만 돌려주는 취소는 409 이고 PG 를 부르지 않음")
    void unknownBlocksOtherCancels() {
        Lines l = lines(4_000, 16_000, 10_000, 10_000);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()),
                "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        assertCode(() -> cancelService.cancel(l.orderNo(), 10_000, "변심", l.userId(), key()), "CANCEL_IN_PROGRESS");
        assertCode(() -> cancelService.cancel(l.orderNo(), 1_000, "포인트만", l.userId(), key()), "CANCEL_IN_PROGRESS");
        jdbc.update("update orders set line_cancel_started_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10), l.orderNo());
        assertCode(() -> cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key()),
                "CANCEL_IN_PROGRESS");

        assertThat(pgCalls(l.orderNo())).hasSize(1);
        assertThat(refunds("point_histories", new Paid(l.orderNo(), l.userId(), 0))).isEmpty();
    }

    @Test
    @DisplayName("줄 취소의 결과를 모르는 채 5분이 지나도 다른 줄은 거절되고, 확정 뒤 이어서 취소")
    void lineStaysBlockedUntilConfirmed() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        assertPaymentCode(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()),
                "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        jdbc.update("update orders set line_cancel_started_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10), l.orderNo());
        assertCode(() -> cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key()),
                "CANCEL_IN_PROGRESS");

        checkDue(l.orderNo());
        cancelService.cancelLine(l.orderNo(), l.item(1), "변심", l.userId(), key());

        assertThat(status(l.orderNo())).isEqualTo("CANCELED");
        assertThat(ledgerRefunded(l.orderNo())).isEqualTo(20_000);
        assertThat(pg().refunded(paymentKey(l.orderNo()))).isEqualTo(20_000);
    }

    @Test
    @DisplayName("같은 키로 다시, PG 는 환불함: 유예 없이 처음 취소의 결과를 받고 취소를 다시 보내지 않음")
    void sameKeyFindsRefund() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        String key = key();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        CancelResult result = http(p, key, 3_000);

        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertThat(http(p, key, 3_000)).isEqualTo(result);
        assertThat(pgCalls(p)).hasSize(1);
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("같은 키로 다시, PG 는 환불 안 함: 유예 안에는 확인 중, 지나면 환불 안 됨. 취소를 다시 보내지 않음")
    void sameKeyFindsNothing() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        String key = key();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        int lookups = pg().lookupCalls();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        assertThat(pg().lookupCalls()).as("처음 재요청은 바로 조회").isEqualTo(lookups + 1);
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        assertThat(pg().lookupCalls()).as("다음 조회 시각 전에는 조회하지 않음").isEqualTo(lookups + 1);
        expire(p.orderNo(), 31);
        assertThatThrownBy(() -> http(p, key, 3_000)).isInstanceOfSatisfying(OrderException.class, e -> {
            assertThat(e.code()).isEqualTo("CANCEL_NOT_PERFORMED");
            assertThat(e.getMessage()).contains("환불되지 않았습니다", "새 요청");
        });
        assertCode(() -> http(p, key, 3_000), "CANCEL_NOT_PERFORMED");

        assertThat(pgCalls(p)).hasSize(1);
        assertThat(ledgerRefunded(p.orderNo())).isZero();
        assertThat(http(p, key(), 3_000).refundedCard()).isEqualTo(3_000);
        assertThat(pgCalls(p).stream().map(PgCancelCommand::idempotencyKey).distinct()).as("같은 순번").hasSize(1);
    }

    @Test
    @DisplayName("다른 키 둘이 동시에 확인을 지남: 행 하나, PG 취소 한 번, 늦은 쪽은 409")
    void twoKeysAtOnce() {
        Paid p = paid(10_000, 0);
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        doAnswer(i -> {
            Object result = i.callRealMethod();
            bothChecked.await(20, TimeUnit.SECONDS);
            return result;
        }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx))
                .checkBeforeSend(anyString(), any(), anyInt());
        List<String> outcomes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Runnable attempt = () -> {
            try {
                cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), key());
                outcomes.add("OK");
            } catch (OrderException e) {
                outcomes.add(e.code());
            }
        };

        CompletableFuture<Void> first = async(attempt);
        CompletableFuture<Void> second = async(attempt);
        done(first);
        done(second);

        assertThat(outcomes).containsExactlyInAnyOrder("OK", "CANCEL_IN_PROGRESS");
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(pgCalls(p)).hasSize(1);
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("배치의 확정, 같은 키 재요청, 사람의 확정, 원 요청의 늦은 성공이 겹침: 장부와 정산 한 번")
    void confirmationsOverlapWithLateOriginal() {
        Paid p = paid(10_000, 0);
        String key = key();
        Gate gate = new Gate();
        pg().afterNextCancel(gate::hold);
        AtomicReference<CancelResult> original = new AtomicReference<>();
        CompletableFuture<Void> first = async(() ->
                original.set(cancelService.cancel(p.orderNo(), 10_000, "변심", p.userId(), key)));
        await(gate.entered);
        expire(p.orderNo(), 31);
        long id = rowId(p.orderNo());
        String transactionKey = pg().cancels(paymentKey(p.orderNo())).get(0).transactionKey();

        List<CompletableFuture<Void>> others = List.of(
                async(() -> cancelService.checkUnknownOutcomes(1000)),
                async(() -> tolerate(() -> cancelService.cancel(p.orderNo(), 10_000, "변심", p.userId(), key))),
                async(() -> tolerate(() -> adminService.resolve(id, Decision.REFUNDED, "PG 확인", transactionKey,
                        null, "admin1"))));
        others.forEach(CustomerCancelSettlementScenarios::done);
        gate.release.countDown();
        done(first);
        // 겹쳐서 진 쪽이 남긴 정산이 있으면 배치가 잇는다
        makeDue(p);
        cancelService.settleOverdue(1000);

        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertThat(original.get().refundedCard()).isEqualTo(10_000);
        assertThat(ledgerRefunded(p.orderNo())).isEqualTo(10_000);
        assertThat(historyReasons(p).stream().filter(r -> r.contains("PG거래키="))).hasSize(1);
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(stock(p.productId())).isEqualTo(3);
        assertThat(pgCalls(p)).hasSize(1);
    }

    @Test
    @DisplayName("표식이 안 보이고 PG 잔액만 다름: 자동으로 닫지 않고 사람에게 감. 40분 뒤 정합성 검사에 잡힘")
    void missingMarkerGoesToHuman() {
        Paid p = paid(10_000, 0);
        pg().rewriteReasons(r -> "고객 요청");
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        String key = key();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(column(p, "last_error")).containsExactly("PG_CANCEL_NOT_FOUND");
        assertThat(column(p, "unknown_reason")).as("처음 까닭은 남음").containsExactly("CANCEL_OUTCOME_UNKNOWN");
        assertThat(ledgerRefunded(p.orderNo())).isZero();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        age(p, 39);
        assertThat(violates(Invariant.CANCEL_OUTCOME_OVERDUE, p)).isFalse();
        age(p, 41);
        assertThat(violates(Invariant.CANCEL_OUTCOME_OVERDUE, p)).isTrue();

        long id = rowId(p.orderNo());
        assertCode(() -> adminService.resolve(id, Decision.NOT_REFUNDED, "확인", null, null, "admin1"),
                "CANCEL_BALANCE_CONFIRM_REQUIRED");
        assertCode(() -> adminService.resolve(id, Decision.NOT_REFUNDED, "확인", null, 10_000L, "admin1"),
                "CANCEL_BALANCE_CONFIRM_REQUIRED");
        var resolved = adminService.resolve(id, Decision.REFUNDED, "PG 화면 확인",
                pg().cancels(paymentKey(p.orderNo())).get(0).transactionKey(), null, "admin1");

        assertThat(resolved.status()).isEqualTo(CustomerCancelStatus.SETTLED);
        assertThat(resolved.resolvedBy()).isEqualTo("admin1");
        assertThat(resolved.resolveReason()).isEqualTo("PG 화면 확인");
        assertThat(resolved.resolvedAt()).isNotNull();
        assertRefundedOnce(p, 3_000);
        assertThat(violates(Invariant.CANCEL_OUTCOME_OVERDUE, p)).isFalse();
    }

    @Test
    @DisplayName("PG 가 404 를 주면 유예가 지나도 닫지 않음")
    void unknownLookupNeverCloses() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        pg().lookup(LedgerPgStub.Lookup.NOT_FOUND);

        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(column(p, "last_error")).containsExactly("LOOKUP_UNAVAILABLE");
        long id = rowId(p.orderNo());
        assertThatThrownBy(() -> adminService.resolve(id, Decision.NOT_REFUNDED, "확인", null, null, "admin1"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo("CANCEL_LOOKUP_UNAVAILABLE"));
    }

    @Test
    @DisplayName("표식은 같은데 금액이 다르거나 DONE 이 아니면 자동 확정하지 않음. 마감하면 새 취소를 받음")
    void mismatchStaysForHuman() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        String key = key();
        assertPaymentCode(() -> http(p, key, 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        String paymentKey = paymentKey(p.orderNo());
        pg().changeAmounts(paymentKey, 2_000);
        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
        assertThat(column(p, "last_error")).containsExactly("PG_CANCEL_MISMATCH");
        long id = rowId(p.orderNo());
        assertCode(() -> adminService.resolve(id, Decision.REFUNDED, "확인",
                pg().cancels(paymentKey).get(0).transactionKey(), null, "admin1"), "CANCEL_RESOLUTION_REJECTED");

        pg().changeAmounts(paymentKey, 3_000);
        pg().markCancels(paymentKey, "IN_PROGRESS");
        makeDue(p);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");

        var closed = adminService.close(id, "금액이 맞지 않음", "admin1");

        assertThat(closed.status()).isEqualTo(CustomerCancelStatus.CLOSED_BY_OPERATOR);
        assertThat(ledgerRefunded(p.orderNo())).as("장부는 그대로").isZero();
        assertThat(reversed(p)).isZero();
        assertCode(() -> http(p, key, 3_000), "CANCEL_CLOSED_BY_OPERATOR");
        assertThat(http(p, key(), 3_000).refundedCard()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("사람의 「환불됨」: 쓴 거래키, 금액이 다른 거래, 강제 취소의 거래, 다른 고객 취소의 거래, 없는 거래는 거절")
    void resolveRefundedRejects() {
        Paid p = paid(10_000, 0);
        http(p, key(), 3_000);
        deliver(force(p, 3_000));
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        long id = jdbc.queryForObject("select id from customer_cancels where order_no = ? and status = 'OUTCOME_UNKNOWN'",
                Long.class, p.orderNo());
        String paymentKey = paymentKey(p.orderNo());
        String used = pg().cancels(paymentKey).get(0).transactionKey();
        String forced = pg().cancels(paymentKey).get(1).transactionKey();
        String otherCustomer = pg().externalCancel(paymentKey, "변심 [CC-" + "a".repeat(32) + "]", 3_000);
        String otherAmount = pg().externalCancel(paymentKey, "PG 화면", 500);

        assertCode(() -> adminService.resolve(id, Decision.REFUNDED, "확인", used, null, "admin1"),
                "INVALID_STATE_TRANSITION");
        expire(p.orderNo(), 31);
        assertRejected(id, used, "이미 쓴");
        assertRejected(id, forced, "");
        assertRejected(id, otherCustomer, "다른 고객 취소");
        assertRejected(id, otherAmount, "다릅니다");
        assertRejected(id, "no-such-key", "없습니다");
        assertCode(() -> adminService.resolve(id, Decision.REFUNDED, "확인", "  ", null, "admin1"), "INVALID_REQUEST");
        assertCode(() -> adminService.resolve(id, Decision.REFUNDED, " ", used, null, "admin1"), "INVALID_REQUEST");
        assertCode(() -> adminService.resolve(id, null, "확인", used, null, "admin1"), "INVALID_REQUEST");

        assertThat(ledgerRefunded(p.orderNo())).isEqualTo(6_000);
    }

    @Test
    @DisplayName("강제 취소의 거래는 장부가 쓰기 전이라도 표식으로 거절")
    void resolveRefundedRejectsForceMarker() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        String forced = pg().externalCancel(paymentKey(p.orderNo()), "분쟁 [FC-7-abcd1234]", 3_000);
        expire(p.orderNo(), 31);

        assertRejected(rowId(p.orderNo()), forced, "강제 취소");
    }

    @Test
    @DisplayName("사람이 「환불되지 않음」을 골랐는데 PG 에 표식이 있으면 거절")
    void resolveNotRefundedRejectsMarker() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        expire(p.orderNo(), 31);

        assertCode(() -> adminService.resolve(rowId(p.orderNo()), Decision.NOT_REFUNDED, "확인", null, 7_000L, "admin1"),
                "CANCEL_RESOLUTION_REJECTED");

        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
    }

    @Test
    @DisplayName("사람의 「환불되지 않음」: 진행 표식을 풀고 다음 취소를 받음. 그 뒤 「환불됨」도 확정할 수 있음")
    void resolveNotRefundedThenRefunded() {
        Lines l = lines(0, 20_000, 10_000, 10_000);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> cancelService.cancelLine(l.orderNo(), l.item(0), "변심", l.userId(), key()),
                "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        expire(l.orderNo(), 31);
        long id = rowId(l.orderNo());

        var resolved = adminService.resolve(id, Decision.NOT_REFUNDED, "PG에 없음", null, null, "admin1");

        assertThat(resolved.status()).isEqualTo(CustomerCancelStatus.NOT_CANCELED);
        assertThat(resolved.resolvedBy()).isEqualTo("admin1");
        assertThat(claim(l.orderNo())).isNull();
        assertCode(() -> adminService.resolve(id, Decision.NOT_REFUNDED, "확인", null, null, "admin2"),
                "CUSTOMER_CANCEL_ALREADY_FINISHED");
        pg().arriveLate(pgCalls(l.orderNo()).get(0));
        var refunded = adminService.resolve(id, Decision.REFUNDED, "뒤늦게 확인",
                pg().cancels(paymentKey(l.orderNo())).get(0).transactionKey(), null, "admin2");
        assertThat(refunded.status()).isEqualTo(CustomerCancelStatus.SETTLED);
        assertThat(ledgerRefunded(l.orderNo())).isEqualTo(10_000);
        assertThat(stock(l.productId(0))).isEqualTo(3);
    }

    @Test
    @DisplayName("환불 안 됨으로 닫은 뒤 원 요청의 성공이 늦게 옴: 장부 반영과 정산")
    void lateSuccessAfterNotCanceled() {
        Paid p = paid(10_000, 0);
        Gate gate = new Gate();
        pg().beforeNextCancel(gate::hold);
        AtomicReference<CancelResult> original = new AtomicReference<>();
        CompletableFuture<Void> first = async(() ->
                original.set(cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), key())));
        await(gate.entered);
        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p)).containsExactly("NOT_CANCELED");

        gate.release.countDown();
        done(first);

        assertThat(original.get().refundedCard()).isEqualTo(3_000);
        assertThat(rowStatus(p)).containsExactly("SETTLED");
        assertRefundedOnce(p, 3_000);
    }

    @Test
    @DisplayName("환불 안 됨 뒤 새 취소가 앞 응답을 받음: 새 행이 사람에게 보이고, 앞 행을 환불됨으로 확정하면 새 행은 닫힘")
    void newCancelReceivesPreviousResponse() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        long previous = rowId(p.orderNo());
        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);
        pg().arriveLate(pgCalls(p).get(0));

        assertPaymentCode(() -> http(p, key(), 2_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        assertThat(rowStatus(p)).containsExactly("NOT_CANCELED", "OUTCOME_UNKNOWN");
        assertThat(column(p, "unknown_reason").get(1)).isEqualTo("PREVIOUS_CANCEL_UNRESOLVED");

        adminService.resolve(previous, Decision.REFUNDED, "PG 확인",
                pg().cancels(paymentKey(p.orderNo())).get(0).transactionKey(), null, "admin1");
        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);

        assertThat(rowStatus(p)).containsExactly("SETTLED", "NOT_CANCELED");
        assertThat(pg().refunded(paymentKey(p.orderNo()))).isEqualTo(3_000);
        assertThat(ledgerRefunded(p.orderNo())).isEqualTo(3_000);
    }

    @Test
    @DisplayName("결과를 모르는 행은 정산하지 않음: 포인트, 월렛, 재고 그대로")
    void unresolvedRowIsNotSettled() {
        Paid p = paidWith(2_000, 1_000, 7_000);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 10_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        assertCode(() -> cancelTx.resume(p.orderNo(), rowId(p.orderNo())), "CANCEL_OUTCOME_UNKNOWN");

        assertThat(refunds("point_histories", p)).isEmpty();
        assertThat(refunds("wallet_transactions", p)).isEmpty();
        assertThat(stock(p.productId())).isEqualTo(2);
        assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");
    }

    @Test
    @DisplayName("33분 뒤 확정돼 SETTLING 이 돼도 정산 지연 경보가 바로 울리지 않음")
    void lateConfirmationDoesNotAlarmAtOnce() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.LOSE_RESPONSE);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        jdbc.update("update customer_cancels set created_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(33), p.orderNo());
        failSettleOnce(new IllegalStateException("정산 중단"));

        checkDue(p);

        assertThat(rowStatus(p)).containsExactly("SETTLING");
        assertThat(violates(Invariant.CANCEL_SETTLEMENT_OVERDUE, p)).isFalse();
    }

    @Test
    @DisplayName("유예는 설정으로 늘릴 수 있고 5분 아래로는 내려가지 않음")
    void missingGraceHasFloor() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        CancelTx target = AopTestUtils.getUltimateTargetObject(cancelTx);
        try {
            ReflectionTestUtils.setField(target, "missingGrace", Duration.ofHours(2));
            expire(p.orderNo(), 31);
            cancelService.checkUnknownOutcomes(1000);
            assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");

            ReflectionTestUtils.setField(target, "missingGrace", Duration.ofMinutes(1));
            expire(p.orderNo(), 4);
            cancelService.checkUnknownOutcomes(1000);
            assertThat(rowStatus(p)).containsExactly("OUTCOME_UNKNOWN");

            expire(p.orderNo(), 6);
            cancelService.checkUnknownOutcomes(1000);
            assertThat(rowStatus(p)).containsExactly("NOT_CANCELED");
        } finally {
            ReflectionTestUtils.setField(target, "missingGrace", Duration.ofMinutes(30));
        }
    }

    @Test
    @DisplayName("다음 조회는 유예가 끝나는 시각을 넘겨 미루지 않음")
    void backoffStopsAtGraceEnd() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        expire(p.orderNo(), 29);
        jdbc.update("update customer_cancels set retry_count = 10 where order_no = ?", p.orderNo());

        cancelService.checkUnknownOutcomes(1000);

        CustomerCancel row = customerCancels.findById(rowId(p.orderNo())).orElseThrow();
        assertThat(row.getNextRetryAt()).isBetween(row.getLeaseUntil().plus(Duration.ofMinutes(30)),
                row.getLeaseUntil().plus(Duration.ofMinutes(30)).plusSeconds(1));
    }

    @Test
    @DisplayName("PG 조회가 모두 실패하는데 행이 100건: 한 회차에 3건 뒤 멈추고, 조회한 행은 뒤로 미룸")
    void lookupOutageStopsTheRound() {
        closeLeftovers();
        for (int i = 0; i < 100; i++) {
            unknownCancel();
        }
        pg().lookup(LedgerPgStub.Lookup.CIRCUIT_OPEN);
        int before = pg().lookupCalls();

        cancelService.checkUnknownOutcomes(20);
        assertThat(pg().lookupCalls() - before).isEqualTo(3);
        cancelService.checkUnknownOutcomes(20);
        assertThat(pg().lookupCalls() - before).as("다음 회차는 다른 행").isEqualTo(6);

        assertThat(jdbc.queryForObject("select count(*) from customer_cancels where status = 'OUTCOME_UNKNOWN'",
                Integer.class)).as("모든 행은 그대로").isEqualTo(100);
        closeLeftovers();
    }

    @Test
    @DisplayName("조회 서킷이 열려 있으면 그 회차를 바로 끝냄")
    void openCircuitEndsTheRound() {
        closeLeftovers();
        unknownCancel();
        unknownCancel();
        pg().lookup(LedgerPgStub.Lookup.BREAKER_OPEN);
        int before = pg().lookupCalls();

        cancelService.checkUnknownOutcomes(20);

        assertThat(pg().lookupCalls() - before).isEqualTo(1);
        closeLeftovers();
    }

    @Test
    @DisplayName("주문 조회의 lastCancel 은 확인 중, 환불 안 됨을 보이고 다른 사용자는 볼 수 없음")
    void lastCancelInOrderQuery() {
        Paid p = paid(10_000, 0);
        assertThat(orderQueryService.getOrder(p.orderNo(), p.userId()).lastCancel()).isNull();
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");

        var checking = orderQueryService.getOrder(p.orderNo(), p.userId()).lastCancel();
        assertThat(checking.status()).isEqualTo("CHECKING");
        assertThat(checking.cardAmount()).isEqualTo(3_000);
        assertThatThrownBy(() -> orderQueryService.getOrder(p.orderNo(), p.userId() + 1))
                .isInstanceOf(OrderException.class);

        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(lastCancel(p)).isEqualTo("NOT_REFUNDED");
    }

    private void unknownCancel() {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(Fault.TIMEOUT_UNPROCESSED);
        assertPaymentCode(() -> http(p, key(), 3_000), "CANCEL_OUTCOME_UNKNOWN", "확인 중");
        makeDue(p);
    }

    /** 앞선 시험이 남긴 결과 모름 행을 치운다. */
    private void closeLeftovers() {
        jdbc.update("update customer_cancels set status = 'CLOSED_BY_OPERATOR', in_flight_order_no = null"
                + " where status in ('SENDING', 'OUTCOME_UNKNOWN')");
    }

    // ---- 도우미 ----

    private boolean paidWithoutPayment(String orderNo) {
        // samples 는 100건까지만 읽어, 앞 시험의 주문이 쌓이면 「안 잡힘」이 빈 확인이 된다
        return jdbc.queryForObject("SELECT COUNT(*) FROM (" + Invariant.ORDER_PAID_PAYMENT_NOT_DONE.sql() + ") v"
                + " WHERE v.ref = ?", Integer.class, LocalDateTime.now(ZoneOffset.UTC).plusDays(1), orderNo) > 0;
    }

    private void assertPaymentCode(Runnable call, String code, String messagePart) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(PaymentException.class, e -> {
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.getMessage()).contains(messagePart).doesNotContain("카드 환불은 확정", "카드는 환불됐");
        });
    }

    private void assertRejected(long id, String transactionKey, String messagePart) {
        assertThatThrownBy(() -> adminService.resolve(id, Decision.REFUNDED, "확인", transactionKey, null, "admin1"))
                .isInstanceOfSatisfying(OrderException.class, e -> {
                    assertThat(e.code()).isEqualTo("CANCEL_RESOLUTION_REJECTED");
                    assertThat(e.getMessage()).contains(messagePart);
                });
    }

    /** 겹친 쪽이 지면 거절을 받는다. 어느 쪽이 이기는지는 정하지 않는다. */
    private static void tolerate(Runnable call) {
        try {
            call.run();
        } catch (com.beomsu.becommerce.shared.DomainException ignored) {
            // 진 쪽
        }
    }

    /**
     * 임대가 {@code minutesAgo} 분 전에 끝난 것으로 만들고 바로 조회할 때가 되게 한다. 애플리케이션이 읽는 시각이라 JPA 로
     * 쓴다. JDBC 로 직접 쓰면 H2 가 시험 서버의 시간대로 해석한다.
     */
    void expire(String orderNo, int minutesAgo) {
        Instant now = AppClock.now();
        transaction.executeWithoutResult(tx -> entityManager.createQuery(
                        "update CustomerCancel c set c.leaseUntil = :lease, c.nextRetryAt = :next"
                                + " where c.orderNo = :orderNo and c.leaseUntil is not null")
                .setParameter("lease", now.minus(Duration.ofMinutes(minutesAgo)).minusSeconds(1))
                .setParameter("next", now.minus(Duration.ofDays(1)))
                .setParameter("orderNo", orderNo)
                .executeUpdate());
    }

    private void checkDue(Paid p) {
        checkDue(p.orderNo());
    }

    private void checkDue(String orderNo) {
        makeDue(orderNo);
        cancelService.checkUnknownOutcomes(1000);
    }

    /** 장부 반영 트랜잭션이 세 번 모두 롤백된다. */
    private void failRecordThreeTimes() {
        doAnswer(new org.mockito.stubbing.Answer<Object>() {
            private final AtomicInteger calls = new AtomicInteger();

            @Override
            public Object answer(org.mockito.invocation.InvocationOnMock i) throws Throwable {
                if (calls.incrementAndGet() <= 3) {
                    throw new CannotAcquireLockException("교착");
                }
                return i.callRealMethod();
            }
        }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx)).recordApplied(anyLong(), any());
    }

    private List<String> column(Paid p, String column) {
        return jdbc.queryForList("select " + column + " from customer_cancels where order_no = ? order by id",
                String.class, p.orderNo());
    }

    private List<String> historyReasons(Paid p) {
        return jdbc.queryForList("select h.reason from payment_history h join payments p on p.id = h.payment_id"
                + " where p.order_no = ? and h.reason is not null order by h.id", String.class, p.orderNo());
    }

    private String lastCancel(Paid p) {
        return orderQueryService.getOrder(p.orderNo(), p.userId()).lastCancel().status();
    }

    private boolean violates(Invariant invariant, Paid p) {
        return new IntegrityCheckService(jdbc, 0).samples(invariant, Duration.ZERO, 100_000).contains(p.orderNo());
    }

    record Paid(String orderNo, long userId, long productId) {
    }

    record Lines(String orderNo, long userId, List<Long> products, List<Long> items) {
        long item(int i) {
            return items.get(i);
        }

        long productId(int i) {
            return products.get(i);
        }
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    /** 컨트롤러와 같은 길(멱등 기록 포함). */
    CancelResult http(Paid p, String key, long amount) {
        return controller.cancel(p.orderNo(), key, new CancelController.CancelRequest(amount, "변심"),
                () -> String.valueOf(p.userId())).getBody();
    }

    private void check(Paid p, CancelTx.Plan plan, int seq) {
        transaction.executeWithoutResult(s -> cancelTx.checkBeforeSend(p.orderNo(), plan, seq));
    }

    private static CancelTx.Plan seeing(CancelTx.Plan p, long rows) {
        return new CancelTx.Plan(p.userId(), p.alloc(), p.fully(), p.orderItemId(), p.line(), p.policy(), rows,
                p.cancelSeq(), p.claimedAt(), p.request());
    }

    private void failSettleOnce(RuntimeException failure) {
        doThrow(failure).doCallRealMethod().when(pointService).reverseEarn(anyLong(), anyLong(), anyString());
    }

    /** 행을 넣은 뒤 실패시켜 장부 반영 트랜잭션이 통째로 롤백되게 한다. */
    private void failRecordOnce(RuntimeException failure) {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(i -> {
            i.callRealMethod();
            if (calls.incrementAndGet() == 1) {
                throw failure;
            }
            return null;
        }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx)).recordApplied(anyLong(), any());
    }

    /** 10,000원 상품 하나(재고 3)를 카드와 포인트로 결제한 PAID 주문. */
    Paid paid(long card, long point) {
        return paidWith(point, 0, card);
    }

    Paid paidWith(long point, long wallet, long card) {
        long userId = user();
        long productId = product(3);
        String orderNo = orders.saveAndFlush(Order.create(userId,
                List.of(OrderItem.of(productId, "상품", 10_000, 1)))).getOrderNo();
        pay(orderNo, userId, card, point, wallet);
        return new Paid(orderNo, userId, productId);
    }

    /** 가격을 정한 줄 여러 개의 주문. 상품마다 재고 3 가운데 1을 판다. */
    Lines lines(long point, long card, long... prices) {
        long userId = user();
        List<Long> products = java.util.Arrays.stream(prices).mapToObj(price -> product(3)).toList();
        List<OrderItem> items = new java.util.ArrayList<>();
        for (int i = 0; i < prices.length; i++) {
            items.add(OrderItem.of(products.get(i), "상품" + i, prices[i], 1));
        }
        return placed(orders.saveAndFlush(Order.create(userId, items)).getOrderNo(), userId, products, point, card);
    }

    private Lines couponLines() {
        long userId = user();
        List<Long> products = List.of(product(3), product(3));
        String orderNo = orders.saveAndFlush(Order.create(userId,
                List.of(OrderItem.of(products.get(0), "A", 10_000, 1), OrderItem.of(products.get(1), "B", 10_000, 1)),
                new CouponTerms("SHARED2000", 2_000, 0, 6_000))).getOrderNo();
        return placed(orderNo, userId, products, 0, 18_000);
    }

    private Lines placed(String orderNo, long userId, List<Long> products, long point, long card) {
        pay(orderNo, userId, card, point, 0);
        List<Long> items = products.stream().map(product -> itemId(orderNo, product)).toList();
        return new Lines(orderNo, userId, products, items);
    }

    private long itemId(String orderNo, long productId) {
        return jdbc.queryForObject("select i.id from order_items i join orders o on o.id = i.order_id"
                + " where o.order_no = ? and i.product_id = ?", Long.class, orderNo, productId);
    }

    private void pay(String orderNo, long userId, long card, long point, long wallet) {
        if (point > 0) {
            pointService.earn(userId, point, "seed-" + UUID.randomUUID());
        }
        if (wallet > 0) {
            walletService.charge(userId, wallet);
        }
        String paymentKey = "pk-" + UUID.randomUUID();
        long paymentId = checkoutTx.reserve(orderNo, paymentKey, Money.krw(card), point, wallet, userId).paymentId();
        checkoutTx.settle(orderNo, paymentId, Money.krw(card), point, wallet,
                paymentService.pgApprove(orderNo, paymentKey, Money.krw(card)));
    }

    PaymentForceCanceledEvent force(Paid p, long amount) {
        long paymentId = jdbc.queryForObject("select id from payments where order_no = ?", Long.class, p.orderNo());
        long id = forceCancelService.request(paymentId, amount, "분쟁 정정", "maker").id();
        assertThat(forceCancelService.approve(id, "checker").status()).isEqualTo("EXECUTED");
        return probe.forcedOf(p.orderNo()).stream().filter(e -> e.requestId() == id).findFirst().orElseThrow();
    }

    void deliver(PaymentForceCanceledEvent event) {
        OrderAfterForceCancelScenarios.MANUAL.set(true);
        try {
            forceCancelOrderTx.apply(event);
        } finally {
            OrderAfterForceCancelScenarios.MANUAL.set(false);
        }
    }

    void makeDue(Paid p) {
        makeDue(p.orderNo());
    }

    void makeDue(String orderNo) {
        jdbc.update("update customer_cancels set next_retry_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(1), orderNo);
    }

    private void age(Paid p, int minutes) {
        jdbc.update("update customer_cancels set created_at = ?, settling_at = ? where order_no = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(minutes),
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(minutes), p.orderNo());
    }

    String status(Paid p) {
        return status(p.orderNo());
    }

    String status(String orderNo) {
        return jdbc.queryForObject("select status from orders where order_no = ?", String.class, orderNo);
    }

    private Object claim(String orderNo) {
        return jdbc.queryForMap("select line_cancel_started_at as claimed from orders where order_no = ?", orderNo)
                .get("claimed");
    }

    int stock(long productId) {
        return jdbc.queryForObject("select quantity from stock where product_id = ?", Integer.class, productId);
    }

    String paymentKey(String orderNo) {
        return jdbc.queryForObject("select payment_key from payments where order_no = ?", String.class, orderNo);
    }

    List<PgCancelCommand> pgCalls(Paid p) {
        return pgCalls(p.orderNo());
    }

    List<PgCancelCommand> pgCalls(String orderNo) {
        String paymentKey = paymentKey(orderNo);
        return pg().cancelCalls().stream().filter(c -> c.paymentKey().equals(paymentKey)).toList();
    }

    long ledgerRefunded(String orderNo) {
        return jdbc.queryForObject("select amount - balance_amount from payments where order_no = ?",
                Long.class, orderNo);
    }

    void assertRefundedOnce(Paid p, long amount) {
        assertThat(pg().refunded(paymentKey(p.orderNo()))).as("PG 환불액").isEqualTo(amount);
        assertThat(ledgerRefunded(p.orderNo())).as("장부 환불액").isEqualTo(amount);
    }

    private List<Long> refunds(String table, Paid p) {
        return jdbc.queryForList("select amount from " + table + " where order_no = ? and type = 'REFUND'",
                Long.class, p.orderNo());
    }

    long reversed(Paid p) {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from point_histories"
                + " where order_no = ? and type = 'EARN_REVERSAL'", Long.class, p.orderNo());
    }

    List<String> checks(Paid p) {
        return jdbc.queryForList("select status from stock_checks where order_no = ?", String.class, p.orderNo());
    }

    List<String> rowStatus(Paid p) {
        return rowStatus(p.orderNo());
    }

    List<String> rowStatus(String orderNo) {
        return jdbc.queryForList("select status from customer_cancels where order_no = ? order by id", String.class,
                orderNo);
    }

    long rowId(String orderNo) {
        return jdbc.queryForObject("select id from customer_cancels where order_no = ?", Long.class, orderNo);
    }

    private int idempotencyRecords(String key) {
        return jdbc.queryForObject("select count(*) from idempotency_keys where idempotency_key = ?", Integer.class, key);
    }

    static void assertPending(org.assertj.core.api.ThrowableAssert.ThrowingCallable work) {
        assertThatThrownBy(work).isInstanceOf(CancelPendingException.class);
    }

    static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable work, String code) {
        assertThatThrownBy(work).isInstanceOfSatisfying(OrderException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    private static void assertReused(org.assertj.core.api.ThrowableAssert.ThrowingCallable work) {
        assertThatThrownBy(work).isInstanceOfSatisfying(IdempotencyException.class,
                e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED"));
    }

    CompletableFuture<Void> async(Runnable work) {
        return CompletableFuture.runAsync(work, pool);
    }

    static void done(CompletableFuture<?> work) {
        try {
            work.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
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
}
