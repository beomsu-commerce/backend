package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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

    /** 강제 취소의 반영 시점은 시나리오가 정한다. */
    @MockitoSpyBean
    ForceCancelOrderTx listenerTx;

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
        doAnswer(i -> OrderAfterForceCancelScenarios.MANUAL.get() ? i.callRealMethod() : null)
                .when(listenerTx).apply(any());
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
