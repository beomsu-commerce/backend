package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.fraud.internal.FraudPostHocListener;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** ADR-098 의 시나리오를 실 MySQL(Flyway + {@code ddl-auto=validate})에서 돌린다. */
@Tag("integration")
@SpringBootTest
@Import(OrderAfterForceCancelScenarios.ProbeConfig.class)
class CustomerCancelSettlementMySqlTest extends CustomerCancelSettlementScenarios {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CustomerCancelSettlement");
    }

    private static final AtomicLong SEQ = new AtomicLong();

    @MockitoBean
    ResilientPgClient pgClient;

    /** 결제 확정 뒤 비동기로 {@code PaymentService} 를 부른다. 스파이를 준비하는 시나리오와 겹치지 않게 대역으로 둔다. */
    @MockitoBean
    FraudPostHocListener fraudListener;

    /**
     * 강제 취소의 반영 시점은 시나리오가 정한다. 앞 시험의 리스너가 아직 부르는 중에 다시 준비하지 않도록 한 번만 준비하고
     * 시험 사이에 초기화하지 않는다.
     */
    @MockitoSpyBean(reset = MockReset.NONE)
    ForceCancelOrderTx listenerTx;

    private static Object preparedSpy;

    private final LedgerPgStub stub = new LedgerPgStub();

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
        if (preparedSpy != listenerTx) {
            doAnswer(i -> OrderAfterForceCancelScenarios.MANUAL.get() ? i.callRealMethod() : null)
                    .when(listenerTx).apply(any());
            preparedSpy = listenerTx;
        }
    }

    @Override
    long product(int quantity) {
        long id = 90_598_000L + SEQ.incrementAndGet();
        jdbc.update("INSERT INTO products (product_id, name, price) VALUES (?, ?, 10000)", id, "고객 취소 " + id);
        jdbc.update("INSERT INTO stock (product_id, quantity, version) VALUES (?, ?, 0)", id, quantity);
        return id;
    }

    @Override
    long user() {
        return 7_598_000L + SEQ.incrementAndGet();
    }
}
