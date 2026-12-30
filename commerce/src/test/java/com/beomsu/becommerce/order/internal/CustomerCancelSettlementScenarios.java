package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.idempotency.IdempotencyException;
import com.beomsu.becommerce.order.recovery.ForceCancelDelivery;
import com.beomsu.becommerce.order.web.CancelController;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelService;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.reconciliation.integrity.IntegrityCheckService;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.wallet.WalletService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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
    @Autowired ForceCancelService forceCancelService;
    @Autowired ForceCancelOrderTx forceCancelOrderTx;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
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
        Gate gate = new Gate();
        pg().beforeNextCancel(gate::hold);
        AtomicReference<CancelResult> first = new AtomicReference<>();
        AtomicReference<CompletableFuture<Void>> original = new AtomicReference<>();
        Runnable finishOriginal = () -> {
            gate.release.countDown();
            done(original.get());
        };
        // 첫 번째 호출은 앞 요청, 두 번째가 넘겨받은 요청이다
        AtomicInteger calls = new AtomicInteger();
        if (at == Injection.BEFORE_CHECK_TX) {
            doAnswer(i -> {
                if (calls.incrementAndGet() == 2) {
                    finishOriginal.run();
                }
                return i.callRealMethod();
            }).when(AopTestUtils.<PaymentService>getUltimateTargetObject(paymentService))
                    .cancelByOrderNo(anyString(), any(), anyString(), any());
        } else {
            doAnswer(i -> {
                boolean second = calls.incrementAndGet() == 2;
                if (second && at == Injection.BETWEEN_SEQ_AND_ROWS) {
                    finishOriginal.run();
                }
                Object result = i.callRealMethod();
                if (second && at == Injection.AFTER_ROWS) {
                    finishOriginal.run();
                }
                return result;
            }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx))
                    .checkBeforeSend(anyString(), any(), anyInt());
        }
        original.set(async(() -> first.set(cancelService.cancel(p.orderNo(), amount, "변심", p.userId(), key))));
        await(gate.entered);

        CancelResult taken = cancelService.cancel(p.orderNo(), amount, "변심", p.userId(), key);

        assertThat(taken).isEqualTo(first.get());
        assertThat(pgCalls(p).stream().map(PgCancelCommand::idempotencyKey).distinct()).as("PG 멱등키").hasSize(1);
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
        pg().beforeNextCancel(() -> done(async(() ->
                cancelService.cancel(l.orderNo(), 4_000, "포인트만", l.userId(), key))));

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
    @DisplayName("줄 취소의 5분이 지난 뒤 다른 줄 취소가 끝남: 잔액이 남은 채 닫히지 않고 SETTLING 으로 남음")
    void lineShortageThatDoesNotAddUp() {
        Lines l = lines(4_000, 19_000, 10_000, 3_000, 10_000);
        pg().beforeNextCancel(() -> {
            jdbc.update("update orders set line_cancel_started_at = null where order_no = ?", l.orderNo());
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
        pg().beforeNextCancel(() -> done(async(() ->
                cancelService.cancel(p.orderNo(), 4_000, "포인트만", p.userId(), key()))));

        CancelResult result = cancelService.cancel(p.orderNo(), 7_000, "변심", p.userId(), key());

        assertThat(result.refundedPoint()).isZero();
        assertThat(result.refundedCard()).isEqualTo(3_000);
        assertThat(refunds("point_histories", p)).containsExactly(4_000L);
        assertThat(ledgerRefunded(p.orderNo())).isEqualTo(3_000);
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

    // ---- 도우미 ----

    private boolean paidWithoutPayment(String orderNo) {
        // samples 는 100건까지만 읽어, 앞 시험의 주문이 쌓이면 「안 잡힘」이 빈 확인이 된다
        return jdbc.queryForObject("SELECT COUNT(*) FROM (" + Invariant.ORDER_PAID_PAYMENT_NOT_DONE.sql() + ") v"
                + " WHERE v.ref = ?", Integer.class, LocalDateTime.now(ZoneOffset.UTC).plusDays(1), orderNo) > 0;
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
        }).when(AopTestUtils.<CancelTx>getUltimateTargetObject(cancelTx)).recordApplied(anyString(), any());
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
        jdbc.update("update customer_cancels set created_at = ? where order_no = ?",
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
        return jdbc.queryForList("select status from customer_cancels where order_no = ?", String.class, orderNo);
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
