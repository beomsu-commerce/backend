package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.order.catalog.StockRepository;
import com.beomsu.becommerce.order.catalog.StockReservationService;
import com.beomsu.becommerce.order.compensation.CompensationExecutor;
import com.beomsu.becommerce.order.compensation.CompensationService;
import com.beomsu.becommerce.order.compensation.CompensationTask;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelBeans;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelRequest;
import com.beomsu.becommerce.payment.forcecancel.ForceCancelService;
import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentCancelTx;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.point.internal.PointAccount;
import com.beomsu.becommerce.point.internal.PointAccountRepository;
import com.beomsu.becommerce.wallet.WalletService;
import com.beomsu.becommerce.wallet.internal.WalletAccount;
import com.beomsu.becommerce.wallet.internal.WalletAccountRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.atomic.AtomicLong;

/** ADR-097 의 규칙을 H2 위의 실제 JPA · 트랜잭션 프록시로 돌린다. 잠금의 실제 동작은 MySQL 통합 테스트가 본다. */
@DataJpaTest(showSql = false, properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:order-force-cancel;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=30000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = OrderAfterForceCancelTest.TestApp.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderAfterForceCancelTest extends OrderAfterForceCancelScenarios {

    @TestConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {Order.class, StockRepository.class, CompensationTask.class, Payment.class,
            ForceCancelRequest.class, PointAccount.class, WalletAccount.class})
    @EnableJpaRepositories(basePackageClasses = {OrderRepository.class, StockRepository.class, CompensationTask.class,
            PaymentRepository.class, ForceCancelService.class, PointAccountRepository.class,
            WalletAccountRepository.class})
    @Import({ForceCancelBeans.class, PaymentCancelTx.class, PaymentService.class, CompensationService.class,
            CompensationExecutor.class, CancelTx.class, CancelService.class, CheckoutTx.class, OrderClosure.class,
            ForceCancelOrderTx.class, StockCheckService.class, com.beomsu.becommerce.point.PointService.class,
            WalletService.class, StockDeductionService.class, StockReservationService.class,
            OrderAfterForceCancelScenarios.ProbeConfig.class})
    static class TestApp {
        @Bean
        LedgerPgStub ledgerPgStub() {
            return new LedgerPgStub();
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    private static final AtomicLong SEQ = new AtomicLong(100);

    @Autowired
    LedgerPgStub stub;

    @Override
    LedgerPgStub pg() {
        return stub;
    }

    @Override
    long product(int quantity) {
        long id = SEQ.incrementAndGet();
        jdbc.update("insert into stock (product_id, quantity, version) values (?, ?, 0)", id, quantity);
        return id;
    }

    @Override
    long user() {
        return SEQ.incrementAndGet();
    }
}
