package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * ADR-097 의 시나리오를 실 MySQL(Flyway + {@code ddl-auto=validate})에서 돌리고, 실제 리스너 · 재시도 · 재제출과
 * 에스크로를 끝까지 본다.
 *
 * <p>물려받은 시나리오는 반영 시점을 테스트가 정하므로 리스너가 부르는 반영은 건너뛴다. {@link #realListener} 를
 * 켠 테스트만 리스너가 실제로 반영한다.
 */
@Tag("integration")
@SpringBootTest
@Import(OrderAfterForceCancelScenarios.ProbeConfig.class)
class OrderAfterForceCancelMySqlTest extends OrderAfterForceCancelScenarios {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "OrderAfterForceCancel");
    }

    private static final AtomicLong SEQ = new AtomicLong();

    @MockitoBean
    ResilientPgClient pgClient;

    /**
     * 앞 시험의 리스너가 아직 부르는 중에 스파이를 다시 준비하지 않도록 한 번만 준비하고 시험 사이에 초기화하지 않는다. 답은
     * 지금 시험의 것을 쓴다.
     */
    @MockitoSpyBean(reset = MockReset.NONE)
    ForceCancelOrderTx listenerTx;

    private static Object preparedSpy;
    private static volatile OrderAfterForceCancelMySqlTest current;

    @Autowired PurchaseConfirmationService purchaseConfirmationService;
    @Autowired IncompleteEventPublications publications;

    private final LedgerPgStub stub = new LedgerPgStub();
    private final AtomicBoolean realListener = new AtomicBoolean();
    private final AtomicInteger listenerCalls = new AtomicInteger();

    @Override
    LedgerPgStub pg() {
        return stub;
    }

    @BeforeEach
    void wire() {
        when(pgClient.approve(any())).thenAnswer(i -> stub.approve(i.getArgument(0)));
        when(pgClient.cancel(any())).thenAnswer(i -> stub.cancel(i.getArgument(0)));
        when(pgClient.lookupCancellation(anyString(), nullable(String.class)))
                .thenAnswer(i -> stub.lookupCancellation(i.getArgument(0), i.getArgument(1)));
        current = this;
        if (preparedSpy != listenerTx) {
            doAnswer(i -> current.onApply(i)).when(listenerTx).apply(any());
            preparedSpy = listenerTx;
        }
    }

    private Object onApply(InvocationOnMock invocation) throws Throwable {
        if (MANUAL.get()) {
            return invocation.callRealMethod();
        }
        if (realListener.get()) {
            listenerCalls.incrementAndGet();
            return invocation.callRealMethod();
        }
        return null;
    }

    @Override
    long product(int quantity) {
        long id = 90_597_000L + SEQ.incrementAndGet();
        jdbc.update("INSERT INTO products (product_id, name, price) VALUES (?, ?, 10000)", id, "강제 취소 " + id);
        jdbc.update("INSERT INTO stock (product_id, quantity, version) VALUES (?, ?, 0)", id, quantity);
        return id;
    }

    @Override
    long user() {
        return 7_597_000L + SEQ.incrementAndGet();
    }

    @Test
    @DisplayName("리스너: 전액 강제 취소 뒤 주문이 닫히고 구매 확정은 거절")
    void listenerClosesOrder() throws Exception {
        realListener.set(true);
        Paid p = paid(10_000, 0);

        force(p, 10_000);

        awaitTrue(() -> "CANCELED".equals(status(p)));
        awaitTrue(() -> "REFUNDED".equals(escrow(p)));
        assertThat(violates(Invariant.ORDER_PAID_PAYMENT_NOT_DONE, p.orderNo())).isFalse();
        assertThat(codeOf(() -> purchaseConfirmationService.confirmPurchase(p.orderNo(), p.userId())))
                .doesNotStartWith("성공");
    }

    @Test
    @DisplayName("카드 전액 강제 취소 뒤 구매 확정은 거절되고 주문과 에스크로는 그대로")
    void purchaseConfirmationIsRejected() throws Exception {
        realListener.set(true);
        Paid p = paid(4_000, 6_000);

        force(p, 4_000);

        awaitTrue(() -> "REFUNDED".equals(escrow(p)));
        awaitTrue(() -> reversed(p) == 40);
        assertThat(codeOf(() -> purchaseConfirmationService.confirmPurchase(p.orderNo(), p.userId())))
                .doesNotStartWith("성공");
        assertThat(status(p)).isEqualTo("PAID");
        assertThat(escrow(p)).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("리스너: 잠금 실패는 새 트랜잭션으로 다시 해 성공")
    void listenerRetriesInNewTransaction() throws Exception {
        realListener.set(true);
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(i -> {
            i.callRealMethod();
            if (failed.compareAndSet(false, true)) {
                throw new CannotAcquireLockException("교착 주입");
            }
            return null;
        }).when(pointService).reverseEarnOnce(anyLong(), anyLong(), anyString(), anyString());
        Paid p = paid(10_000, 0);

        force(p, 10_000);

        awaitTrue(() -> "CANCELED".equals(status(p)));
        assertThat(listenerCalls).hasValue(2);
        assertThat(reversed(p)).isEqualTo(100);
    }

    @Test
    @DisplayName("리스너: 실패한 발행을 다시 내면 한 번 처리한 것과 같음")
    void resubmittedPublication() throws Exception {
        realListener.set(true);
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(i -> {
            i.callRealMethod();
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("처리 중 중단");
            }
            return null;
        }).when(pointService).reverseEarnOnce(anyLong(), anyLong(), anyString(), anyString());
        Paid p = paid(10_000, 0);

        force(p, 10_000);
        awaitTrue(failed::get);
        assertThat(status(p)).isEqualTo("PAID");
        assertThat(reversed(p)).isZero();

        publications.resubmitIncompletePublications(publication -> publication.getEvent()
                instanceof PaymentForceCanceledEvent e && e.orderNo().equals(p.orderNo()));

        awaitTrue(() -> "CANCELED".equals(status(p)));
        assertThat(reversed(p)).isEqualTo(100);
        assertThat(checks(p)).containsExactly("PENDING");
    }

    private String escrow(Paid p) {
        return jdbc.queryForList("select status from escrow_holds where order_no = ?", String.class, p.orderNo())
                .stream().findFirst().orElse(null);
    }

    /** 비동기 리스너의 결과를 최대 20초 기다린다. */
    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) {
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
