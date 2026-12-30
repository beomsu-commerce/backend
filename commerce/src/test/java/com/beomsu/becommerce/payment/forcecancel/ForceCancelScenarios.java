package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.order.compensation.CompensationExecutor;
import com.beomsu.becommerce.order.compensation.CompensationService;
import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.shared.AppClock;
import com.beomsu.becommerce.shared.Money;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-095 검증 표의 흐름. 상태 있는 PG 대역으로 "PG 환불 합계 = 장부 환불 합계"를 본다.
 * H2(기본 스위트)와 실 MySQL(통합) 두 곳에서 같은 시나리오를 돌린다.
 */
abstract class ForceCancelScenarios {

    static final long APPROVED = 10_000;
    /** 임대 3분 + 유예 30분 */
    static final Duration AFTER_GRACE = Duration.ofMinutes(34);

    /**
     * 커밋된 취소 이벤트를 모은다. {@link #failNextCommit} 는 결과 커밋 실패를 만든다.
     *
     * <p>{@code @SpringBootTest} 에서는 Modulith 가 이 빈을 프록시로 감싼다. 프록시의 필드는 비어 있어
     * 밖에서는 메서드로만 다룬다.
     */
    static class EventProbe {
        private final List<PaymentCanceledEvent> committed = new CopyOnWriteArrayList<>();
        private final AtomicBoolean failNext = new AtomicBoolean();
        private final List<PaymentForceCanceledEvent> forced = new CopyOnWriteArrayList<>();

        public void failNextCommit() {
            failNext.set(true);
        }

        @EventListener
        void inTransaction(PaymentCanceledEvent event) {
            if (failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("결과 커밋 실패 주입");
            }
        }

        @TransactionalEventListener
        void afterCommit(PaymentCanceledEvent event) {
            committed.add(event);
        }

        @TransactionalEventListener
        void forceAfterCommit(PaymentForceCanceledEvent event) {
            forced.add(event);
        }

        public List<PaymentForceCanceledEvent> forcedOf(String orderNo) {
            return forced.stream().filter(e -> e.orderNo().equals(orderNo)).toList();
        }

        public List<PaymentCanceledEvent> of(String orderNo) {
            return committed.stream().filter(e -> e.orderNo().equals(orderNo)).toList();
        }
    }

    @TestConfiguration
    static class ProbeConfig {
        @Bean
        EventProbe eventProbe() {
            return new EventProbe();
        }
    }

    static final class MovableClock extends Clock {
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        void advance(Duration by) {
            now = now.plus(by);
        }

        void set(Instant at) {
            now = at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Autowired ForceCancelService service;
    @Autowired ForceCancelTx tx;
    @Autowired ForceCancelRecovery recovery;
    @Autowired ForceCancelRequestRepository repository;
    @Autowired PaymentService paymentService;
    @Autowired PaymentRepository paymentRepository;
    @Autowired CompensationService compensationService;
    @Autowired CompensationExecutor compensationExecutor;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired EventProbe events;
    @Autowired MeterRegistry meterRegistry;

    final MovableClock clock = new MovableClock();

    /** 상태 있는 PG 대역. 각 하위 클래스가 PgClient 자리에 끼운다. */
    abstract LedgerPgStub pg();

    @BeforeEach
    void startClock() {
        AppClock.useForTesting(clock);
        pg().reset();
    }

    @AfterEach
    void resetClock() {
        AppClock.reset();
        // 복구가 앞 테스트의 건을 다시 집지 않게 닫는다
        jdbc.update("update force_cancel_requests set status = 'REJECTED' where status in ('EXECUTING','OUTCOME_UNKNOWN')");
        jdbc.update("update compensation_tasks set status = 'DONE' where status = 'PENDING'");
    }

    // ---- 트랜잭션 경계 ----

    @Test
    @DisplayName("PG 호출(조회 · 취소) 중에는 활성 트랜잭션이 없고, 트랜잭션 안에서는 승인할 수 없다")
    void noTransactionWhileCallingPg() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        List<Boolean> active = new ArrayList<>();
        pg().beforeNextLookup(() -> active.add(TransactionSynchronizationManager.isActualTransactionActive()));
        pg().beforeNextCancel(() -> active.add(TransactionSynchronizationManager.isActualTransactionActive()));

        assertThatThrownBy(() -> transaction.execute(s -> service.approve(id, "checker")))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(service.approve(id, "checker").status()).isEqualTo("EXECUTED");

        assertThat(active).containsExactly(false, false);
        assertRefunded(order, 4_000);
        assertThat(events.of(order.orderNo())).singleElement()
                .satisfies(e -> assertThat(e.cancelSeq()).isEqualTo(1));
        assertThat(marker(order)).isNull();
    }

    // ---- 프로세스 종료 · 커밋 실패 ----

    @Test
    @DisplayName("승인 커밋 뒤 호출 직전에 죽으면 PG 취소 0, 유예 뒤 FAILED, 잔액 그대로")
    void diedBeforeSending() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        tx.start(id, "checker");

        clock.advance(Duration.ofMinutes(4));   // 임대만 지남
        recovery.recover();
        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");

        clock.advance(AFTER_GRACE);
        recovery.recover();

        assertThat(statusOf(id)).isEqualTo("FAILED");
        assertThat(pg().cancelCalls()).isEmpty();
        assertThat(marker(order)).isNull();
        assertRefunded(order, 0);
    }

    @Test
    @DisplayName("PG 성공 뒤 결과를 커밋하기 전에 죽으면 조회로 EXECUTED, 취소 · 잔액 · 이벤트 모두 1번")
    void diedAfterPgSuccess() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        var execution = tx.start(id, "checker");
        pg().cancel(PgCancelCommand.forceCancel(execution.paymentKey(), execution.amount(), execution.reason(),
                execution.provider(), id));

        clock.advance(Duration.ofMinutes(4));
        recovery.recover();
        recovery.recover();

        assertExecutedOnce(order, id, 4_000);
    }

    @Test
    @DisplayName("결과 커밋이 실패하면 504 이고 EXECUTING 으로 남아, 조회로 EXECUTED")
    void resultCommitFailed() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        events.failNextCommit();

        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");
        assertThat(statusOf(id)).isEqualTo("EXECUTING");

        clock.advance(Duration.ofMinutes(4));
        recovery.recover();

        assertExecutedOnce(order, id, 4_000);
    }

    // ---- 재승인 ----

    @Test
    @DisplayName("같은 결제의 다른 강제취소가 진행 중이면 409 CANCEL_IN_PROGRESS 이고 요청은 REQUESTED")
    void secondRequestWaits() {
        Order order = paidOrder();
        long first = request(order, 4_000);
        long second = request(order, 3_000);
        tx.start(first, "checker");

        assertCode(() -> service.approve(second, "checker"), "CANCEL_IN_PROGRESS");

        assertThat(statusOf(second)).isEqualTo("REQUESTED");
        assertThat(marker(order)).isEqualTo(first);
    }

    @Test
    @DisplayName("503(연결 실패) 뒤 재승인하면 1번 성공")
    void retryAfterNotSent() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().failNextCancel(LedgerPgStub.Fault.BEFORE_SEND);

        assertCode(() -> service.approve(id, "checker"), "CANCEL_CONNECT_FAILED");
        assertThat(statusOf(id)).isEqualTo("REQUESTED");
        assertThat(marker(order)).isNull();

        assertThat(service.approve(id, "checker").status()).isEqualTo("EXECUTED");
        assertExecutedOnce(order, id, 4_000);
        assertThat(pg().cancelCalls()).hasSize(2).extracting(PgCancelCommand::idempotencyKey)
                .containsOnly("cancel:" + order.paymentKey() + ":force:" + id);
    }

    @Test
    @DisplayName("504 뒤 재승인은 409 이고 PG 로 다시 나가지 않는다")
    void noRetryAfterUnknown() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);

        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");
        assertCode(() -> service.approve(id, "checker"), "INVALID_STATE_TRANSITION");

        assertThat(pg().cancelCalls()).hasSize(1);
        recovery.recover();
        assertExecutedOnce(order, id, 4_000);
    }

    @Test
    @DisplayName("보내기 전 조회 실패 · 미지원 · 남은 임대 부족이면 보내지 않고 REQUESTED")
    void notSentBeforeCancel() {
        Order order = paidOrder();
        long id = request(order, 4_000);

        pg().lookup(LedgerPgStub.Lookup.CIRCUIT_OPEN);
        assertCode(() -> service.approve(id, "checker"), "CANCEL_CONNECT_FAILED");
        pg().lookup(LedgerPgStub.Lookup.UNSUPPORTED);
        assertThatThrownBy(() -> service.approve(id, "checker")).hasMessageContaining("지원하지 않아");
        pg().lookup(LedgerPgStub.Lookup.NORMAL);
        pg().beforeNextLookup(() -> clock.advance(Duration.ofSeconds(120)));   // 남은 임대 60초
        assertCode(() -> service.approve(id, "checker"), "CANCEL_CONNECT_FAILED");

        assertThat(statusOf(id)).isEqualTo("REQUESTED");
        assertThat(pg().cancelCalls()).isEmpty();
        assertThat(marker(order)).isNull();
    }

    @Test
    @DisplayName("PG 가 취소 불가로 확정했거나 다른 취소로 이미 전액 취소됐으면 FAILED, 409")
    void definiteRejection() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        // 조회 뒤 · 취소 전에 PG 쪽에서 전액이 취소된다
        pg().beforeNextCancel(() -> pg().cancel(new PgCancelCommand(order.paymentKey(), APPROVED, "PG 화면", 99)));

        assertCode(() -> service.approve(id, "checker"), "CANCEL_NOT_RETRYABLE");

        assertThat(statusOf(id)).isEqualTo("FAILED");
        assertThat(marker(order)).isNull();
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
    }

    @Test
    @DisplayName("미확정 결제는 PAYMENT_UNRESOLVED, 전액 취소된 결제는 PAYMENT_ALREADY_SETTLED")
    void approvalGuards() {
        Order unknown = paidOrder();
        long first = request(unknown, 4_000);
        jdbc.update("update payments set status = 'UNKNOWN' where order_no = ?", unknown.orderNo());
        Order canceled = paidOrder();
        long second = request(canceled, 4_000);
        paymentService.cancelByOrderNo(canceled.orderNo(), Money.krw(APPROVED), "전액");

        assertCode(() -> service.approve(first, "checker"), "PAYMENT_UNRESOLVED");
        assertCode(() -> service.approve(second, "checker"), "PAYMENT_ALREADY_SETTLED");

        assertThat(List.of(statusOf(first), statusOf(second))).containsOnly("REQUESTED");
    }

    @Test
    @DisplayName("요청자 본인의 승인과 없는 요청은 거절하고 PG 를 부르지 않는다")
    void approverGuards() {
        Order order = paidOrder();
        long id = request(order, 4_000);

        assertCode(() -> service.approve(id, "maker"), "MAKER_CHECKER_VIOLATION");
        assertCode(() -> service.approve(Long.MAX_VALUE, "checker"), "FORCE_CANCEL_NOT_FOUND");

        assertThat(statusOf(id)).isEqualTo("REQUESTED");
        assertThat(marker(order)).isNull();
        assertThat(pg().cancelCalls()).isEmpty();
    }

    // ---- 늦게 도착한 응답 ----

    @Test
    @DisplayName("실행 2 중에 온 실행 1의 늦은 실패는 버리고, FAILED 뒤의 늦은 성공은 EXECUTED 로 반영한다")
    void lateResponses() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        var first = tx.start(id, "checker");
        tx.recordNotSent(id, first.executionNo(), "보내지 않음");
        var second = tx.start(id, "checker");

        tx.recordFailed(id, first.executionNo(), "늦은 실패");
        tx.recordNotSent(id, first.executionNo(), "늦은 실패");
        tx.recordUnknown(id, first.executionNo(), "늦은 실패");
        assertThat(statusOf(id)).isEqualTo("EXECUTING");

        tx.recordFailed(id, second.executionNo(), "거절");
        assertThat(statusOf(id)).isEqualTo("FAILED");
        tx.applySuccess(id, "late-tx", clock.instant());
        tx.applySuccess(id, "late-tx", clock.instant());

        assertThat(statusOf(id)).isEqualTo("EXECUTED");
        assertThat(balanceOf(order)).isEqualTo(APPROVED - 4_000);
        assertThat(events.of(order.orderNo())).hasSize(1);
        // 늦게 온 중복 성공은 강제 취소 이벤트를 다시 내지 않는다
        assertThat(events.forcedOf(order.orderNo())).hasSize(1);
    }

    @Test
    @DisplayName("바로 끝난 강제 취소는 강제 취소 이벤트를 한 번 낸다")
    void immediateSuccessPublishesForceCancelEvent() {
        Order order = paidOrder();
        long id = request(order, 4_000);

        service.approve(id, "checker");

        assertExecutedOnce(order, id, 4_000);
    }

    @Test
    @DisplayName("요청 2가 진행 중일 때 요청 1의 늦은 성공이 와도 요청 2의 진행 표시는 남는다")
    void lateSuccessKeepsNewerMarker() {
        Order order = paidOrder();
        long first = request(order, 4_000);
        var execution = tx.start(first, "checker");
        tx.recordFailed(first, execution.executionNo(), "거절");
        long second = request(order, 3_000);
        tx.start(second, "checker");

        tx.applySuccess(first, "late-tx", clock.instant());

        assertThat(statusOf(first)).isEqualTo("EXECUTED");
        assertThat(marker(order)).isEqualTo(second);
    }

    @Test
    @DisplayName("요청 2가 진행 중일 때 요청 1의 반영하지 못하는 늦은 성공이 와도 요청 2의 진행 표시는 남는다")
    void lateSuccessThatCannotBeAppliedKeepsNewerMarker() {
        Order order = paidOrder();
        long first = request(order, 4_000);
        var execution = tx.start(first, "checker");
        tx.recordFailed(first, execution.executionNo(), "거절");
        long second = request(order, 3_000);
        tx.start(second, "checker");
        jdbc.update("update payments set balance_amount = 1000 where order_no = ?", order.orderNo());

        assertThat(tx.applySuccess(first, "late-tx", clock.instant()).applied())
                .isEqualTo(ForceCancelTx.Applied.CANNOT_APPLY);

        assertThat(statusOf(first)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(marker(order)).isEqualTo(second);
    }

    @Test
    @DisplayName("PG 는 성공했는데 장부 잔액이 모자라면 OUTCOME_UNKNOWN 으로 남기고 반영하지 않는다")
    void successThatCannotBeApplied() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        tx.start(id, "checker");
        jdbc.update("update payments set balance_amount = 1000 where order_no = ?", order.orderNo());

        assertThat(tx.applySuccess(id, "tx", clock.instant()).applied())
                .isEqualTo(ForceCancelTx.Applied.CANNOT_APPLY);

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(balanceOf(order)).isEqualTo(1_000);
        assertThat(marker(order)).isEqualTo(id);
    }

    @Test
    @DisplayName("FAILED 뒤의 늦은 성공을 장부에 담지 못하면 OUTCOME_UNKNOWN 으로 되돌리고 결제를 다시 점유한다")
    void lateSuccessThatCannotBeAppliedReclaimsPayment() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        var execution = tx.start(id, "checker");
        tx.recordFailed(id, execution.executionNo(), "거절");
        assertThat(marker(order)).isNull();
        jdbc.update("update payments set balance_amount = 1000 where order_no = ?", order.orderNo());

        assertThat(tx.applySuccess(id, "late-tx", clock.instant()).applied())
                .isEqualTo(ForceCancelTx.Applied.CANNOT_APPLY);

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(marker(order)).isEqualTo(id);
    }

    // ---- 고객 취소와의 겹침 ----

    @Test
    @DisplayName("남은 잔액보다 큰 고객 취소는 CANCEL_AMOUNT_EXCEEDED 이고 PG 로 보내지 않는다")
    void customerCancelOverBalanceIsNotSent() {
        Order order = paidOrder();
        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(4_000), "고객");

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(6_001), "고객"),
                "CANCEL_AMOUNT_EXCEEDED");

        assertThat(pg().cancelCalls()).hasSize(1);
        assertRefunded(order, 4_000);
    }

    @Test
    @DisplayName("고객 부분 취소가 PG 에서만 끝난 상태의 강제 취소는 409 이고 PG 합계는 고객 취소 1번")
    void unknownCustomerCancelBlocksForceCancel() {
        Order order = paidOrder();
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(3_000), "고객"),
                "CANCEL_OUTCOME_UNKNOWN");
        long id = request(order, 3_000);

        assertCode(() -> service.approve(id, "checker"), "CANCEL_STATE_MISMATCH");

        assertThat(statusOf(id)).isEqualTo("REQUESTED");
        assertThat(pg().refunded(order.paymentKey())).isEqualTo(3_000);
        assertThat(pg().cancelCalls()).hasSize(1);
    }

    @Test
    @DisplayName("고객의 PG 호출 중에 강제 취소가 반영되면 둘 다 반영되고 이벤트 순번은 1과 2, 고객 멱등키는 그대로")
    void forceCancelDuringCustomerCancel() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().beforeNextCancel(() -> inOtherThread(() -> service.approve(id, "checker")));

        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(3_000), "고객");

        assertRefunded(order, 7_000);
        assertThat(events.of(order.orderNo())).extracting(PaymentCanceledEvent::cancelSeq).containsExactly(1, 2);
        assertThat(pg().cancelCalls()).extracting(PgCancelCommand::idempotencyKey).containsExactly(
                "cancel:" + order.paymentKey() + ":force:" + id, "cancel:" + order.paymentKey() + ":1");

        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(1_000), "고객");
        assertThat(pg().cancelCalls().get(2).idempotencyKey()).isEqualTo("cancel:" + order.paymentKey() + ":2");
        assertRefunded(order, 8_000);
    }

    @ParameterizedTest
    @ValueSource(longs = {3_000, APPROVED})
    @DisplayName("강제 전액 취소와 겹친 고객 취소(부분 · 전액)는 PAYMENT_ALREADY_SETTLED 이고 장부는 강제 취소만")
    void alreadyCanceledByForceFullCancel(long customerAmount) {
        Order order = paidOrder();
        long id = request(order, APPROVED);
        pg().beforeNextCancel(() -> inOtherThread(() -> service.approve(id, "checker")));

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(customerAmount), "고객"),
                "PAYMENT_ALREADY_SETTLED");

        assertRefunded(order, APPROVED);
        assertThat(events.of(order.orderNo())).hasSize(1);
    }

    @Test
    @DisplayName("PG 가 새로 취소에 성공했는데 장부가 이미 전액 취소면 CANCEL_STATE_MISMATCH")
    void freshPgSuccessOnCanceledLedgerIsMismatch() {
        Order order = paidOrder();
        pg().beforeNextCancel(() -> jdbc.update(
                "update payments set status = 'CANCELED', balance_amount = 0 where order_no = ?", order.orderNo()));

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(3_000), "고객"),
                "CANCEL_STATE_MISMATCH");
    }

    @Test
    @DisplayName("강제 취소가 진행 중이면 고객 취소의 \"이미 취소됨\"을 장부에 반영하지 않는다")
    void alreadyCanceledIsNotAppliedWhileForceCancelRuns() {
        Order order = paidOrder();
        long id = request(order, APPROVED);
        // 고객의 PG 호출 중에 강제 취소가 승인되고 PG 까지 끝났으나 장부 반영은 아직이다
        pg().beforeNextCancel(() -> inOtherThread(() -> {
            var execution = tx.start(id, "checker");
            pg().cancel(PgCancelCommand.forceCancel(execution.paymentKey(), execution.amount(), execution.reason(),
                    execution.provider(), id));
        }));

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(APPROVED), "고객"),
                "CANCEL_IN_PROGRESS");

        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(events.of(order.orderNo())).isEmpty();
        assertThat(marker(order)).isEqualTo(id);
    }

    @Test
    @DisplayName("고객 부분 취소의 \"이미 취소됨\"은 장부에 반영하지 않고, 잔액 전부일 때만 반영한다")
    void alreadyCanceledNeedsWholeBalance() {
        Order order = paidOrder();
        pg().cancel(new PgCancelCommand(order.paymentKey(), APPROVED, "PG 화면", 99));

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(3_000), "고객"),
                "CANCEL_STATE_MISMATCH");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);

        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(APPROVED), "고객");
        assertRefunded(order, APPROVED);
    }

    @Test
    @DisplayName("강제 취소 진행 중의 고객 취소는 PG 로 보내지 않고 CANCEL_IN_PROGRESS")
    void customerCancelStopsWhileForceCancelRuns() {
        Order order = paidOrder();
        tx.start(request(order, 4_000), "checker");

        assertCode(() -> paymentService.cancelByOrderNo(order.orderNo(), Money.krw(1_000), "고객"),
                "CANCEL_IN_PROGRESS");

        assertThat(pg().cancelCalls()).isEmpty();
    }

    @Test
    @DisplayName("보상 태스크가 진행 중 강제 취소를 만나면 보류로 커밋하고 횟수는 그대로")
    void compensationHolds() {
        Order order = paidOrder();
        tx.start(request(order, 4_000), "checker");
        long taskId = task(order, 1_000);

        compensationExecutor.attempt(taskId);

        assertThat(task(taskId)).containsExactly("PENDING", "0", "SKIPPED_UNRESOLVED");
    }

    @Test
    @DisplayName("보상 태스크가 PG 를 부르는 사이에 강제 취소가 커밋돼도 둘 다 반영한다(바깥 트랜잭션의 낡은 결제를 다시 읽음)")
    void compensationSurvivesConcurrentForceCancel() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        long taskId = task(order, 1_000);
        pg().beforeNextCancel(() -> inOtherThread(() -> service.approve(id, "checker")));

        compensationExecutor.attempt(taskId);

        assertThat(task(taskId)).containsExactly("DONE", "0", "SUCCEEDED");
        assertRefunded(order, 5_000);
    }

    @Test
    @DisplayName("보상 중에 강제 전액 취소가 끝나 \"이미 취소됨\"을 받으면 횟수 · 경보 없이 DONE")
    void compensationSettledByForceFullCancel() {
        Order order = paidOrder();
        long id = request(order, APPROVED);
        long taskId = task(order, 1_000);
        double exhausted = meterRegistry.counter("compensation.exhausted").count();
        pg().beforeNextCancel(() -> inOtherThread(() -> service.approve(id, "checker")));

        compensationExecutor.attempt(taskId);

        assertThat(task(taskId)).containsExactly("DONE", "0", "SUCCEEDED");
        assertThat(meterRegistry.counter("compensation.exhausted").count()).isEqualTo(exhausted);
        assertRefunded(order, APPROVED);
    }

    @Test
    @DisplayName("보상의 취소가 장부와 어긋나면 FAILED 로 넘기되 결과는 모름으로 남긴다")
    void compensationStateMismatch() {
        Order order = paidOrder();
        pg().cancel(new PgCancelCommand(order.paymentKey(), APPROVED, "PG 화면", 99));
        long taskId = task(order, 1_000);

        compensationExecutor.attempt(taskId);

        assertThat(task(taskId)).containsExactly("FAILED", "5", "OUTCOME_UNKNOWN");
    }

    // ---- 겹친 고객 취소 · PG 금액 대조(ADR-096) ----

    @ParameterizedTest(name = "먼저 PG 로 간 취소 {0}원, 그 사이 끝난 취소 {1}원")
    @CsvSource({"3000, 4000", "4000, 3000", "3000, 3000"})
    @DisplayName("겹친 고객 부분 취소는 먼저 끝난 쪽만 성공하고 PG 와 장부가 같다")
    void overlappingCustomerCancels(long slow, long fast) {
        Order order = paidOrder();
        pg().beforeNextCancel(() -> inOtherThread(() -> customerCancel(order, fast)));

        // 진 쪽은 순번이 이미 반영돼 있어 금액과 상관없이 CANCEL_IN_PROGRESS 다
        assertCode(() -> customerCancel(order, slow), "CANCEL_IN_PROGRESS");

        assertRefunded(order, fast);
        assertThat(events.of(order.orderNo())).hasSize(1);
    }

    @Test
    @DisplayName("응답을 잃은 뒤 다른 금액은 거절하고, 앞 금액을 다시 보내면 앞 금액만 한 번 반영한다")
    void differentAmountAfterLostResponse() {
        Order order = paidOrder();
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertCode(() -> customerCancel(order, 3_000), "CANCEL_OUTCOME_UNKNOWN");

        assertThatThrownBy(() -> customerCancel(order, 4_000))
                .isInstanceOfSatisfying(PaymentException.class, e -> {
                    assertThat(e.code()).isEqualTo("PREVIOUS_CANCEL_UNRESOLVED");
                    assertThat(e.getMessage()).contains("3000원");
                });
        assertThat(balanceOf(order)).isEqualTo(APPROVED);

        customerCancel(order, 3_000);

        assertRefunded(order, 3_000);
        assertThat(events.of(order.orderNo())).hasSize(1);
    }

    @Test
    @DisplayName("PG 에 닿지 않은 취소 뒤의 다른 금액은 통과한다")
    void differentAmountAfterNotSent() {
        Order order = paidOrder();
        pg().failNextCancel(LedgerPgStub.Fault.BEFORE_SEND);
        assertCode(() -> customerCancel(order, 3_000), "CANCEL_CONNECT_FAILED");

        customerCancel(order, 4_000);

        assertRefunded(order, 4_000);
    }

    @Test
    @DisplayName("PG 응답에 금액이 없으면 CANCEL_OUTCOME_UNKNOWN 이고 장부는 그대로")
    void responseWithoutAmount() {
        Order order = paidOrder();
        pg().failNextCancel(LedgerPgStub.Fault.NO_AMOUNT);

        assertCode(() -> customerCancel(order, 3_000), "CANCEL_OUTCOME_UNKNOWN");

        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(events.of(order.orderNo())).isEmpty();
    }

    @Test
    @DisplayName("보상 태스크가 다른 금액의 응답을 받으면 FAILED, 결과 모름이고 다시 보내지 않는다")
    void compensationReceivesPreviousAmount() {
        Order order = paidOrder();
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertCode(() -> customerCancel(order, 3_000), "CANCEL_OUTCOME_UNKNOWN");
        long taskId = task(order, APPROVED);

        compensationExecutor.attempt(taskId);
        compensationExecutor.attempt(taskId);

        assertThat(task(taskId)).containsExactly("FAILED", "5", "OUTCOME_UNKNOWN");
        assertThat(pg().cancelCalls()).hasSize(2);
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
    }

    @Test
    @DisplayName("강제 취소가 다른 금액의 응답을 받으면 OUTCOME_UNKNOWN 이고 장부에 반영하지 않는다")
    void forceCancelReceivesDifferentAmount() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        // 같은 멱등키의 다른 금액이 PG 에 먼저 닿는다
        pg().beforeNextCancel(() -> pg().cancel(
                PgCancelCommand.forceCancel(order.paymentKey(), 2_000, "먼저 닿은 요청", null, id)));

        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(events.of(order.orderNo())).isEmpty();
        assertThat(marker(order)).isEqualTo(id);
    }

    @Test
    @DisplayName("강제 취소 응답에 금액이 없으면 OUTCOME_UNKNOWN 이고 조회로 EXECUTED")
    void forceCancelWithoutAmountIsConfirmedByLookup() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().failNextCancel(LedgerPgStub.Fault.NO_AMOUNT);

        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");
        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);

        recovery.recover();

        assertExecutedOnce(order, id, 4_000);
    }

    // ---- 복구 · 수동 확정 ----

    @ParameterizedTest
    @EnumSource(value = LedgerPgStub.Lookup.class, names = {"NOT_FOUND", "EMPTY", "CIRCUIT_OPEN", "UNSUPPORTED"})
    @DisplayName("조회가 404 · 빈 응답 · 서킷 · 미지원이면 유예가 지나도 OUTCOME_UNKNOWN, 수동 확정 가능")
    void unreadableLookupKeepsUnknown(LedgerPgStub.Lookup mode) {
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");
        pg().lookup(mode);

        clock.advance(AFTER_GRACE);
        recovery.recover();
        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");

        service.resolve(id, "resolver", true, "PG 화면 확인", "screen-" + id, clock.instant());
        assertExecutedOnce(order, id, 4_000);
    }

    @Test
    @DisplayName("조회한 취소 금액이 요청과 다르면 확정하지 않는다")
    void differentAmountIsNotConfirmed() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        var execution = tx.start(id, "checker");
        pg().cancel(PgCancelCommand.forceCancel(execution.paymentKey(), 2_000, execution.reason(),
                execution.provider(), id));

        clock.advance(AFTER_GRACE);
        recovery.recover();

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(events.of(order.orderNo())).isEmpty();
    }

    @Test
    @DisplayName("조회한 취소가 DONE 이 아니면 반영하지 않고 실패로 닫지도 않는다")
    void unfinishedPgCancelStaysUnknown() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        var execution = tx.start(id, "checker");
        pg().cancel(PgCancelCommand.forceCancel(execution.paymentKey(), execution.amount(), execution.reason(),
                execution.provider(), id));
        // 남은 금액은 장부와 같고 내 취소는 처리 중이다
        pg().markCancels(order.paymentKey(), "IN_PROGRESS");

        clock.advance(AFTER_GRACE);
        recovery.recover();

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(marker(order)).isEqualTo(id);
        assertThat(events.of(order.orderNo())).isEmpty();
    }

    @Test
    @DisplayName("수동 확정의 취소 시각은 이번 승인 시각보다 1분 넘게 앞설 수 없다")
    void resolveRejectsCanceledAtBeforeApproval() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        Instant firstApprovedAt = clock.instant();
        var first = tx.start(id, "checker");
        tx.recordNotSent(id, first.executionNo(), "보내지 않음");
        clock.advance(Duration.ofMinutes(10));
        Instant approvedAt = clock.instant();
        tx.start(id, "checker");
        clock.advance(AFTER_GRACE);

        for (Instant early : List.of(firstApprovedAt, approvedAt.minusSeconds(61))) {
            assertCode(() -> service.resolve(id, "resolver", true, "확인", "screen-" + id, early),
                    "INVALID_RESOLUTION");
        }
        assertThat(statusOf(id)).isEqualTo("EXECUTING");

        service.resolve(id, "resolver", true, "확인", "screen-" + id, approvedAt.minusSeconds(60));
        assertThat(statusOf(id)).isEqualTo("EXECUTED");
    }

    @Test
    @DisplayName("수동 확정의 취소 시각이 미래면 INVALID_RESOLUTION 이고 상태와 장부는 그대로")
    void resolveRejectsFutureCanceledAt() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        tx.start(id, "checker");
        clock.advance(AFTER_GRACE);

        assertCode(() -> service.resolve(id, "resolver", true, "확인", "screen-" + id, clock.instant().plusSeconds(1)),
                "INVALID_RESOLUTION");

        assertThat(statusOf(id)).isEqualTo("EXECUTING");
        assertThat(balanceOf(order)).isEqualTo(APPROVED);
        assertThat(marker(order)).isEqualTo(id);
        assertThat(events.of(order.orderNo())).isEmpty();
    }

    @Test
    @DisplayName("요청 사유는 300자까지 저장하고, 301자는 저장 전에 INVALID_CANCEL_REASON 으로 거절한다")
    void requestReasonLength() {
        Order order = paidOrder();

        long id = service.request(order.paymentId(), 4_000, "가".repeat(300), "maker").id();
        assertCode(() -> service.request(order.paymentId(), 4_000, "가".repeat(301), "maker"),
                "INVALID_CANCEL_REASON");

        assertThat(jdbc.queryForList("select id from force_cancel_requests where payment_id = ?", Long.class,
                order.paymentId())).containsExactly(id);
    }

    @Test
    @DisplayName("수동 확정의 거래키는 64자까지이고, 가장 긴 사유에 붙여도 이력에 저장된다")
    void resolveTransactionKeyLength() {
        Order order = paidOrder();
        long id = service.request(order.paymentId(), 4_000, "가".repeat(300), "maker").id();
        tx.start(id, "checker");
        clock.advance(AFTER_GRACE);

        assertCode(() -> service.resolve(id, "resolver", true, "확인", "k".repeat(65), clock.instant()),
                "INVALID_RESOLUTION");

        service.resolve(id, "resolver", true, "확인", "k".repeat(64), clock.instant());
        assertThat(statusOf(id)).isEqualTo("EXECUTED");
    }

    @Test
    @DisplayName("복구가 꺼진 채 남은 EXECUTING 은 임대와 유예 뒤에만 수동 확정한다")
    void resolveStuckExecuting() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        tx.start(id, "checker");

        clock.advance(Duration.ofMinutes(20));
        assertCode(() -> service.resolve(id, "resolver", false, "확인", null, null), "INVALID_STATE_TRANSITION");

        clock.advance(Duration.ofMinutes(14));
        assertCode(() -> service.resolve(id, "checker", false, "확인", null, null), "MAKER_CHECKER_VIOLATION");
        assertCode(() -> service.resolve(id, "resolver", false, " ", null, null), "INVALID_RESOLUTION");
        assertCode(() -> service.resolve(id, "resolver", true, "확인", null, null), "INVALID_RESOLUTION");
        var view = service.resolve(id, "resolver", false, "PG 화면에 취소 없음", null, null);

        assertThat(view.status()).isEqualTo("FAILED");
        assertThat(view.resolvedBy()).isEqualTo("resolver");
        assertThat(view.resolveNote()).isEqualTo("PG 화면에 취소 없음");
        assertThat(marker(order)).isNull();
    }

    @Test
    @DisplayName("이미 이력에 있는 거래키로는 확정할 수 없다")
    void resolveRejectsUsedTransactionKey() {
        Order order = paidOrder();
        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(1_000), "고객");
        String used = "tx-cancel:" + order.paymentKey() + ":1";
        long id = request(order, 4_000);
        tx.start(id, "checker");
        clock.advance(AFTER_GRACE);

        assertCode(() -> service.resolve(id, "resolver", true, "확인", used, clock.instant()), "DUPLICATE_REQUEST");

        assertThat(balanceOf(order)).isEqualTo(APPROVED - 1_000);
    }

    @Test
    @DisplayName("표식이 없는데 PG 남은 금액이 장부와 다르면 FAILED 로 닫지 않는다")
    void mismatchedBalanceStaysUnknown() {
        Order order = paidOrder();
        long id = request(order, 4_000);
        tx.start(id, "checker");
        pg().cancel(new PgCancelCommand(order.paymentKey(), 2_000, "PG 화면", 99));

        clock.advance(AFTER_GRACE);
        recovery.recover();

        assertThat(statusOf(id)).isEqualTo("OUTCOME_UNKNOWN");
    }

    @Test
    @DisplayName("사유가 300자여도 200자 안에 표식이 남고, 고객 사유의 표식 모양은 오인하지 않는다")
    void markerSurvivesLongReason() {
        Order order = paidOrder();
        long id = service.request(order.paymentId(), 4_000, "가".repeat(300), "maker").id();
        // 고객이 사유에 표식과 비슷한 글자를 적은 취소(같은 금액, DONE)
        pg().cancel(new PgCancelCommand(order.paymentKey(), 4_000, "[FC-" + id + "-deadbeef]", 98));
        jdbc.update("update payments set balance_amount = 6000 where order_no = ?", order.orderNo());
        var execution = tx.start(id, "checker");

        assertThat(execution.reason()).hasSize(200).matches(".*\\[FC-" + id + "-[0-9a-f]{8}]");

        clock.advance(AFTER_GRACE);
        recovery.recover();
        assertThat(statusOf(id)).as("비슷한 글자의 고객 취소를 내 것으로 보지 않는다").isEqualTo("FAILED");
    }

    @Test
    @DisplayName("자정을 넘겨 복구해도 이벤트의 취소 시각은 PG 의 취소 시각")
    void canceledAtIsPgTime() {
        Instant beforeMidnight = Instant.parse("2031-03-01T14:59:00Z");   // KST 23:59
        clock.set(beforeMidnight);
        Order order = paidOrder();
        long id = request(order, 4_000);
        pg().failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertCode(() -> service.approve(id, "checker"), "CANCEL_OUTCOME_UNKNOWN");

        clock.advance(Duration.ofHours(2));
        recovery.recover();

        assertThat(events.of(order.orderNo())).singleElement()
                .satisfies(e -> assertThat(e.canceledAt()).isEqualTo(beforeMidnight));
    }

    // ---- 도우미 ----

    record Order(long paymentId, String orderNo, String paymentKey) {
    }

    void customerCancel(Order order, long amount) {
        paymentService.cancelByOrderNo(order.orderNo(), Money.krw(amount), "고객");
    }

    Order paidOrder() {
        String orderNo = "fc-" + UUID.randomUUID();
        Payment payment = Payment.initiate(orderNo, Money.krw(APPROVED));
        payment.startApproval("pk-" + orderNo);
        payment.approve("CARD");
        paymentRepository.saveAndFlush(payment);
        pg().approved("pk-" + orderNo, APPROVED);
        return new Order(payment.getId(), orderNo, "pk-" + orderNo);
    }

    long request(Order order, long amount) {
        return service.request(order.paymentId(), amount, "분쟁 정정", "maker").id();
    }

    long task(Order order, long amount) {
        compensationService.enqueueNetworkCancel(order.orderNo(), amount, "보상");
        return jdbc.queryForObject("select id from compensation_tasks where order_no = ?", Long.class, order.orderNo());
    }

    List<String> task(long taskId) {
        return jdbc.queryForObject("select status, retry_count, last_outcome from compensation_tasks where id = ?",
                (rs, n) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3)), taskId);
    }

    String statusOf(long requestId) {
        return jdbc.queryForObject("select status from force_cancel_requests where id = ?", String.class, requestId);
    }

    long balanceOf(Order order) {
        return jdbc.queryForObject("select balance_amount from payments where id = ?", Long.class, order.paymentId());
    }

    Long marker(Order order) {
        return jdbc.queryForObject("select active_force_cancel_id from payments where id = ?", Long.class,
                order.paymentId());
    }

    /** PG 환불 합계 = 장부 환불 합계. */
    void assertRefunded(Order order, long amount) {
        assertThat(pg().refunded(order.paymentKey())).isEqualTo(amount);
        assertThat(APPROVED - balanceOf(order)).isEqualTo(amount);
    }

    void assertExecutedOnce(Order order, long requestId, long amount) {
        assertThat(statusOf(requestId)).isEqualTo("EXECUTED");
        assertRefunded(order, amount);
        assertThat(pg().cancels(order.paymentKey())).hasSize(1);
        assertThat(events.of(order.orderNo())).hasSize(1);
        assertThat(events.forcedOf(order.orderNo())).singleElement().satisfies(e -> {
            assertThat(e.requestId()).isEqualTo(requestId);
            assertThat(e.cancelAmount()).isEqualTo(amount);
            assertThat(e.paymentId()).isEqualTo(
                    jdbc.queryForObject("select id from payments where order_no = ?", Long.class, order.orderNo()));
        });
        assertThat(marker(order)).isNull();
    }

    static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(PaymentException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    /** PG 호출 중에 끼어드는 다른 요청. 부른 쪽의 트랜잭션 · 영속성 컨텍스트와 섞이지 않게 다른 스레드에서 돈다. */
    static void inOtherThread(Runnable work) {
        try {
            CompletableFuture.runAsync(work).get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("끼어든 요청 실패", e);
        }
    }
}
