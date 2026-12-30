package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;

/**
 * 고객 부분 취소가 겹치거나 앞 취소의 결과를 모를 때, <b>고객에게 답한 카드 환불액 = 장부 = PG</b> 인지 실 MySQL 로 본다.
 *
 * <p>PG 대역은 토스처럼 같은 멱등키에 첫 응답을 재생하고 본문의 금액은 비교하지 않는다.
 * 어느 쪽이 거절되는지는 정하지 않는다. 성공이라고 답한 만큼만 환불돼 있어야 한다.
 */
@Tag("integration")
@SpringBootTest
class PartialCancelRefundMatchesPgMySqlTest extends StockReservationTestSupport {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "PartialCancelRefund");
    }

    @MockitoBean
    ResilientPgClient pgClient;

    @Autowired
    CancelService cancelService;

    @Autowired
    com.beomsu.becommerce.point.PointService pointService;

    private final LedgerPgStub pg = new LedgerPgStub();
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final long userId = user();
    private String paymentKey;
    private String orderNo;

    @BeforeEach
    void paidOrder() {
        when(pgClient.approve(any())).thenAnswer(i -> pg.approve(i.getArgument(0)));
        when(pgClient.cancel(any())).thenAnswer(i -> pg.cancel(i.getArgument(0)));
        when(pgClient.lookupCancellation(anyString(), nullable(String.class)))
                .thenAnswer(i -> pg.lookupCancellation(i.getArgument(0), i.getArgument(1)));
        paymentKey = "pk-" + UUID.randomUUID();
        orderNo = order(userId, product(1));
        pay(orderNo, userId, paymentKey);
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("대조군: 겹치지 않은 부분 취소 둘은 둘 다 환불된다")
    void sequentialCancels() {
        long answered = cancel(3_000) + cancel(4_000);

        assertThat(answered).isEqualTo(7_000);
        assertAllAgree(answered);
    }

    @ParameterizedTest(name = "먼저 PG 로 간 취소 {0}원, 그 사이 끝난 취소 {1}원")
    @CsvSource({"3000, 4000", "4000, 3000", "3000, 3000"})
    @DisplayName("한 취소가 PG 를 기다리는 사이 다른 부분 취소가 끝나도 성공이라고 답한 만큼만 환불돼 있다")
    void overlappingCancels(long slow, long fast) throws Exception {
        CountDownLatch inPg = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pg.beforeNextCancel(() -> {
            inPg.countDown();
            await(release);
        });
        var waiting = CompletableFuture.supplyAsync(() -> cancel(slow), pool);
        long answered;
        try {
            assertThat(inPg.await(10, TimeUnit.SECONDS)).isTrue();
            answered = cancel(fast);
        } finally {
            release.countDown();
        }
        answered += waiting.get(30, TimeUnit.SECONDS);

        assertAllAgree(answered);
    }

    @Test
    @DisplayName("응답을 잃은 취소 뒤에 금액이 다른 취소가 오면 장부에 PG 와 다른 금액을 적지 않는다")
    void differentAmountAfterLostResponse() {
        pg.failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        assertThat(cancel(3_000)).as("결과를 모르는 취소는 성공으로 답하지 않는다").isZero();

        long answered = cancel(4_000);

        // PG 는 앞의 3,000원을 이미 환불했을 수 있다. 장부에 반영했다면 그 금액은 PG 와 같아야 한다
        long ledger = ledgerRefunded();
        assertSoftly(s -> {
            s.assertThat(answered).as("고객에게 답한 환불액 = 장부").isEqualTo(ledger);
            if (ledger > 0) {
                s.assertThat(ledger).as("장부 = PG").isEqualTo(pg.refunded(paymentKey));
            }
        });
    }

    @Test
    @DisplayName("응답을 잃은 취소를 같은 키로 다시 보내면 PG 조회로 확정해 한 번만 환불된다")
    void sameKeyRetryAfterLostResponse() {
        pg.failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        String key = UUID.randomUUID().toString();
        assertThat(cancel(3_000, key)).isZero();

        long answered = cancel(3_000, key);

        assertThat(answered).isEqualTo(3_000);
        assertThat(pg.cancelCalls()).hasSize(1);
        assertAllAgree(answered);
    }

    @Test
    @DisplayName("응답을 잃은 뒤 다른 키의 취소는 PG 로 보내지 않고, 앞 키를 다시 보내면 앞 금액만 한 번 반영된다")
    void previousKeyResolvesLostResponse() {
        pg.failNextCancel(LedgerPgStub.Fault.LOSE_RESPONSE);
        String key = UUID.randomUUID().toString();
        assertThat(cancel(3_000, key)).isZero();
        assertThat(cancel(4_000)).isZero();
        assertThat(cancel(3_000)).as("금액이 같아도 새 키는 새 취소다").isZero();
        assertThat(ledgerRefunded()).isZero();

        long answered = cancel(3_000, key);

        assertThat(answered).isEqualTo(3_000);
        assertThat(pg.cancelCalls()).hasSize(1);
        assertAllAgree(answered);
    }

    @Test
    @DisplayName("PG 에 닿지 않은 취소 뒤의 다른 금액은 통과한다")
    void differentAmountAfterNotSent() {
        pg.failNextCancel(LedgerPgStub.Fault.BEFORE_SEND);
        assertThat(cancel(3_000)).isZero();

        long answered = cancel(4_000);

        assertThat(answered).isEqualTo(4_000);
        assertAllAgree(answered);
    }

    @ParameterizedTest(name = "먼저 PG 로 간 취소 {0}원, 그 사이 끝난 취소 {1}원")
    @CsvSource({"5000, 6000", "6000, 5000", "5000, 5000"})
    @DisplayName("포인트를 함께 쓴 주문의 겹친 취소는 포인트 환불 이력도 성공한 쪽 한 건이다")
    void overlappingCancelsWithPoints(long slow, long fast) throws Exception {
        pointService.earn(userId, 10_000, "seed-" + orderNo);
        pointService.use(userId, 2_000, orderNo);
        CountDownLatch inPg = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pg.beforeNextCancel(() -> {
            inPg.countDown();
            await(release);
        });
        var waiting = CompletableFuture.supplyAsync(() -> cancel(slow), pool);
        long answeredCard;
        try {
            assertThat(inPg.await(10, TimeUnit.SECONDS)).isTrue();
            answeredCard = cancel(fast);
        } finally {
            release.countDown();
        }

        assertThat(answeredCard).as("앞 취소가 PG 에 가 있는 동안 온 취소는 거절").isZero();
        long refunded = waiting.get(30, TimeUnit.SECONDS);
        assertThat(refunded).isEqualTo(slow - 2_000);
        assertAllAgree(refunded);
        assertThat(jdbc.queryForList(
                "select amount from point_histories where order_no = ? and type = 'REFUND'", Long.class, orderNo))
                .containsExactly(2_000L);
    }

    /** @return 고객에게 성공으로 답한 카드 환불액. 거절이면 0 */
    private long cancel(long amount) {
        return cancel(amount, UUID.randomUUID().toString());
    }

    private long cancel(long amount, String key) {
        try {
            return cancelService.cancel(orderNo, amount, "부분 취소", userId, key).refundedCard();
        } catch (RuntimeException e) {
            System.out.printf("취소 %d 거절: %s%n", amount, e.getMessage());
            return 0;
        }
    }

    private void assertAllAgree(long answered) {
        assertSoftly(s -> {
            s.assertThat(pg.refunded(paymentKey)).as("PG 환불액 = 고객에게 답한 환불액").isEqualTo(answered);
            s.assertThat(ledgerRefunded()).as("장부 환불액 = 고객에게 답한 환불액").isEqualTo(answered);
        });
    }

    private long ledgerRefunded() {
        return 10_000 - jdbc.queryForObject("select balance_amount from payments where order_no = ?",
                Long.class, orderNo);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
