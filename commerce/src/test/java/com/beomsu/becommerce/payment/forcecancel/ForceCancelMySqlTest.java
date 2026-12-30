package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.pg.LedgerPgStub;
import com.beomsu.becommerce.payment.pg.ResilientPgClient;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;

/**
 * 같은 시나리오를 실 MySQL(Flyway 마이그레이션 + {@code ddl-auto=validate})에서 돌리고, 잠금이 가르는 동시 요청을 본다.
 */
@Tag("integration")
@SpringBootTest
@Import(ForceCancelScenarios.ProbeConfig.class)
class ForceCancelMySqlTest extends ForceCancelScenarios {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "ForceCancel");
    }

    /** 서킷 · 재시도 없이 대역으로 바로 넘긴다. 주입한 실패가 다른 시나리오의 서킷을 열지 않게 한다. */
    @MockitoBean
    ResilientPgClient pgClient;

    private final LedgerPgStub stub = new LedgerPgStub();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @Override
    LedgerPgStub pg() {
        return stub;
    }

    @BeforeEach
    void delegateToStub() {
        when(pgClient.cancel(any())).thenAnswer(i -> stub.cancel(i.getArgument(0)));
        when(pgClient.lookupCancellation(anyString(), nullable(String.class)))
                .thenAnswer(i -> stub.lookupCancellation(i.getArgument(0), i.getArgument(1)));
    }

    @AfterEach
    void shutdownPool() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("같은 요청을 동시에 승인하면 하나만 통과하고 PG 취소는 1번")
    void concurrentApprovalsOfSameRequest() throws Exception {
        for (int round = 0; round < 10; round++) {
            Order order = paidOrder();
            long id = request(order, 4_000);

            List<String> results = together(() -> approve(id, "checker"), () -> approve(id, "checker2"));

            assertThat(results).as("round %d", round)
                    .containsExactlyInAnyOrder("EXECUTED", "INVALID_STATE_TRANSITION");
            assertExecutedOnce(order, id, 4_000);
        }
    }

    @Test
    @DisplayName("승인과 거부를 동시에 하면 하나만 통과하고 PG 취소는 최대 1번")
    void concurrentApproveAndReject() throws Exception {
        for (int round = 0; round < 10; round++) {
            Order order = paidOrder();
            long id = request(order, 4_000);

            List<String> results = together(() -> approve(id, "checker"), () -> {
                try {
                    return service.reject(id, "checker2").status();
                } catch (PaymentException e) {
                    return e.code();
                }
            });

            assertThat(results).as("round %d", round).containsOnlyOnce("INVALID_STATE_TRANSITION");
            if (statusOf(id).equals("REJECTED")) {
                assertRefunded(order, 0);
            } else {
                assertExecutedOnce(order, id, 4_000);
            }
        }
    }

    @Test
    @DisplayName("같은 결제의 두 요청을 동시에 승인하면 한 번에 하나만 진행한다")
    void oneForceCancelPerPaymentAtATime() throws Exception {
        Order order = paidOrder();
        long first = request(order, 4_000);
        long second = request(order, 3_000);
        CountDownLatch inPg = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pg().beforeNextCancel(() -> {
            inPg.countDown();
            await(release);
        });

        var running = CompletableFuture.supplyAsync(() -> approve(first, "checker"), pool);
        try {
            assertThat(inPg.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(approve(second, "checker")).isEqualTo("CANCEL_IN_PROGRESS");
        } finally {
            release.countDown();
        }

        assertThat(running.get(30, TimeUnit.SECONDS)).isEqualTo("EXECUTED");
        assertRefunded(order, 4_000);
        assertThat(statusOf(second)).isEqualTo("REQUESTED");
    }

    /** H2 는 열 길이를 UTF-16 단위로 세어 MySQL 과 달라서, 이모지 경계는 여기서만 본다. */
    @Test
    @DisplayName("요청 사유의 300자는 문자 수라서 이모지 300개도 저장하고 승인되며, 301개는 거절한다")
    void reasonLengthCountsCharactersLikeTheColumn() {
        Order order = paidOrder();
        String reason = "\uD83D\uDE00".repeat(300);

        long id = service.request(order.paymentId(), 4_000, reason, "maker").id();

        assertThat(jdbc.queryForObject("select char_length(reason) from force_cancel_requests where id = ?",
                Integer.class, id)).isEqualTo(300);
        assertCode(() -> service.request(order.paymentId(), 4_000, reason + "\uD83D\uDE00", "maker"),
                "INVALID_CANCEL_REASON");
        assertThat(approve(id, "checker")).isEqualTo("EXECUTED");
    }

    private String approve(long requestId, String approver) {
        try {
            return service.approve(requestId, approver).status();
        } catch (PaymentException e) {
            return e.code();
        }
    }

    private List<String> together(Supplier<String> first, Supplier<String> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        var a = CompletableFuture.supplyAsync(() -> after(barrier, first), pool);
        var b = CompletableFuture.supplyAsync(() -> after(barrier, second), pool);
        return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
    }

    private static String after(CyclicBarrier barrier, Supplier<String> work) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return work.get();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
