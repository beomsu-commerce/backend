package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.order.compensation.CompensationExecutor;
import com.beomsu.becommerce.order.compensation.CompensationService;
import com.beomsu.becommerce.order.compensation.CompensationTask;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentCancelTx;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 흐름과 규칙을 H2 위의 실제 JPA · 트랜잭션 프록시로 돌린다. 동시성 · 잠금은 MySQL 통합 테스트가 본다. */
@DataJpaTest(showSql = false, properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ContextConfiguration(classes = ForceCancelFlowTest.TestApp.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ForceCancelFlowTest extends ForceCancelScenarios {

    @TestConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {Payment.class, ForceCancelRequest.class, CompensationTask.class})
    @EnableJpaRepositories(basePackageClasses = {PaymentRepository.class, ForceCancelRequest.class,
            CompensationTask.class})
    @Import({ForceCancelService.class, ForceCancelTx.class, ForceCancelRecovery.class, PaymentCancelTx.class,
            PaymentService.class, CompensationService.class, CompensationExecutor.class,
            ForceCancelScenarios.ProbeConfig.class})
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

    @Autowired
    LedgerPgStub stub;

    @Override
    LedgerPgStub pg() {
        return stub;
    }
}
