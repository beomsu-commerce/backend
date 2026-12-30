package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.order.catalog.StockRepository;
import com.beomsu.becommerce.order.catalog.StockReservationService;
import com.beomsu.becommerce.order.compensation.CompensationExecutor;
import com.beomsu.becommerce.order.compensation.CompensationService;
import com.beomsu.becommerce.order.compensation.CompensationTask;
import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.payment.PaymentConfirmedEvent;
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
import com.beomsu.becommerce.reconciliation.internal.ExternalRecord;
import com.beomsu.becommerce.reconciliation.internal.InternalRecord;
import com.beomsu.becommerce.reconciliation.internal.ReconResultType;
import com.beomsu.becommerce.reconciliation.internal.ReconciliationResult;
import com.beomsu.becommerce.reconciliation.internal.ReconciliationService;
import com.beomsu.becommerce.shared.AppClock;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** ADR-098 의 규칙을 H2 위의 실제 JPA · 트랜잭션 프록시로 돌린다. 잠금의 실제 동작은 MySQL 통합 테스트가 본다. */
@DataJpaTest(showSql = false, properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:customer-cancel;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=30000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = CustomerCancelSettlementTest.TestApp.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@RecordApplicationEvents
class CustomerCancelSettlementTest extends CustomerCancelSettlementScenarios {

    @Autowired ReconciliationService reconciliationService;
    @Autowired ApplicationEvents published;

    /**
     * 늦은 환불은 여기서만 잡힌다(ADR-099의 남은 위험). 같은 순번은 PG 멱등키가 같아 토스가 앞 요청을 따로 처리하지 않을
     * 것으로 보지만, 그래도 PG 에 나타났을 때를 만든다. 내부 기록은 장부가 낸 이벤트만 쌓는다.
     */
    @ParameterizedTest(name = "대사 거래일이 {0}일 뒤")
    @ValueSource(ints = {0, 1})
    @DisplayName("환불 안 됨으로 닫고 새 취소가 나간 뒤 앞 환불이 PG 에 나타남: 대사가 불일치로 잡음")
    void reconciliationCatchesLateRefund(int daysLater) {
        Paid p = paid(10_000, 0);
        pg().failNextCancel(LedgerPgStub.Fault.TIMEOUT_UNPROCESSED);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> cancelService.cancel(p.orderNo(), 3_000, "변심", p.userId(), key()));
        expire(p.orderNo(), 31);
        cancelService.checkUnknownOutcomes(1000);
        assertThat(rowStatus(p.orderNo())).containsExactly("NOT_CANCELED");
        cancelService.cancel(p.orderNo(), 2_000, "변심", p.userId(), key());
        String lateReason = pgCalls(p.orderNo()).get(0).reason();
        pg().externalCancel(paymentKey(p.orderNo()), lateReason, 3_000);
        published.stream(PaymentConfirmedEvent.class).filter(e -> e.orderNo().equals(p.orderNo()))
                .forEach(reconciliationService::recordInternal);
        published.stream(PaymentCanceledEvent.class).filter(e -> e.orderNo().equals(p.orderNo()))
                .forEach(reconciliationService::reflectCancellation);

        LocalDate today = LocalDate.ofInstant(AppClock.now(), InternalRecord.TRADE_ZONE);
        // PG 파일: 같은 날이면 승인과 두 환불이, 다음 날이면 늦은 환불 한 줄이 실린다
        List<ExternalRecord> file = daysLater == 0
                ? List.of(ExternalRecord.of(p.orderNo(), 10_000), ExternalRecord.of(p.orderNo(), -2_000),
                        ExternalRecord.of(p.orderNo(), -3_000))
                : List.of(ExternalRecord.of(p.orderNo(), -3_000));
        ReconciliationResult result = reconciliationService.reconcile(today.plusDays(daysLater), file).stream()
                .filter(r -> r.getOrderNo().equals(p.orderNo()))
                .findFirst().orElseThrow();

        assertThat(result.getResult())
                .isEqualTo(daysLater == 0 ? ReconResultType.AMOUNT_MISMATCH : ReconResultType.EXTERNAL_ONLY);
    }

    @TestConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {Order.class, StockRepository.class, CompensationTask.class, Payment.class,
            ForceCancelRequest.class, PointAccount.class, WalletAccount.class,
            com.beomsu.becommerce.order.idempotency.IdempotencyRecord.class, InternalRecord.class})
    @EnableJpaRepositories(basePackageClasses = {OrderRepository.class, StockRepository.class, CompensationTask.class,
            PaymentRepository.class, ForceCancelService.class, PointAccountRepository.class,
            WalletAccountRepository.class, com.beomsu.becommerce.order.idempotency.IdempotencyService.class,
            ReconciliationService.class})
    @Import({ForceCancelBeans.class, PaymentCancelTx.class, PaymentService.class, CompensationService.class,
            CompensationExecutor.class, CancelTx.class, CancelService.class, CheckoutTx.class, OrderClosure.class,
            ForceCancelOrderTx.class, StockCheckService.class, com.beomsu.becommerce.point.PointService.class,
            WalletService.class, StockDeductionService.class, StockReservationService.class,
            OrderAfterForceCancelScenarios.ProbeConfig.class, CancelCloseTx.class, CustomerCancelAdminService.class,
            OrderQueryService.class, ReconciliationService.class,
            com.beomsu.becommerce.order.idempotency.IdempotencyService.class,
            com.beomsu.becommerce.order.web.CancelController.class})
    static class TestApp {
        @Bean
        com.fasterxml.jackson.databind.ObjectMapper objectMapper() {
            return new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        }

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
