package com.beomsu.becommerce.reconciliation.internal;

import com.beomsu.becommerce.reconciliation.ReconciliationAdminService;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 하루 내부 기록이 조회 크기를 넘어도 대사가 끝까지 읽는지 실 MySQL 로 본다(#603).
 *
 * <p>조회 크기를 3으로 줄이고, 운영과 같은 입구인 {@link ReconciliationAdminService#run} 으로 돌린다. 연결의 기본 격리
 * 수준은 일부러 READ COMMITTED 로 낮춘다. 대사가 스스로 정한 격리 수준으로 한 시점을 보는지 드러내기 위해서다.
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.batch.read-chunk-size=3",
        "spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED"})
class ReconciliationWholeDayMySqlTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    /** 내부 기록을 한 번 읽은 직후에 한 번만 실행할 일. 페이지 사이에 끼어드는 기록을 만든다. */
    private static final AtomicReference<Runnable> AFTER_FIRST_READ = new AtomicReference<>();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "ReconWholeDay");
    }

    @TestConfiguration
    static class InterleavingConfig {
        @Bean
        static BeanPostProcessor interleaveInternalReads() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof InternalRecordRepository)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{InternalRecordRepository.class}, (proxy, method, args) -> {
                                try {
                                    Object result = method.invoke(bean, args);
                                    if (method.getName().startsWith("findByTradeDate")) {
                                        Runnable action = AFTER_FIRST_READ.getAndSet(null);
                                        if (action != null) {
                                            action.run();
                                        }
                                    }
                                    return result;
                                } catch (InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
                }
            };
        }
    }

    @Autowired ReconciliationAdminService admin;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clear() {
        AFTER_FIRST_READ.set(null);
        jdbc.update("DELETE FROM reconciliation_results");
        jdbc.update("DELETE FROM internal_records");
    }

    @Test
    @DisplayName("조회 크기보다 많아도 정상 결제는 모두 MATCHED 이고, PG 에 없는 마지막 건은 INTERNAL_ONLY 로 나온다")
    void readsPastTheFirstPage() {
        StringBuilder file = header();
        for (int i = 1; i <= 7; i++) {
            record("ord-" + i, 0, 1_000 * i);
            file.append("ord-").append(i).append(',').append(1_000 * i).append('\n');
        }
        record("only-internal", 0, 9_000);

        ReconRunSummary summary = run(file);

        assertThat(summary.matched()).isEqualTo(7);
        assertThat(summary.externalOnly()).isZero();
        assertThat(resultOf("only-internal")).containsExactly("INTERNAL_ONLY");
    }

    @Test
    @DisplayName("같은 주문의 승인과 취소가 다른 페이지에 있어도 합산해 맞춘다")
    void sumsOneOrderAcrossPages() {
        StringBuilder file = header();
        record("split", 0, 10_000);
        for (int i = 1; i <= 4; i++) {
            record("fill-" + i, 0, 1_000);
            file.append("fill-").append(i).append(",1000\n");
        }
        record("split", 1, -3_000);
        file.append("split,10000\nsplit,-3000\n");

        ReconRunSummary summary = run(file);

        assertThat(resultOf("split")).containsExactly("MATCHED");
        assertThat(jdbc.queryForObject("SELECT internal_amount FROM reconciliation_results WHERE order_no = 'split'",
                Long.class)).isEqualTo(7_000L);
        assertThat(summary.pending()).isZero();
    }

    @Test
    @DisplayName("행 수가 조회 크기와 같거나 그 배수일 때도 빠뜨리거나 두 번 세지 않는다")
    void exactMultiplesOfThePageSize() {
        for (int rows : new int[]{3, 6}) {
            clear();
            StringBuilder file = header();
            for (int i = 1; i <= rows; i++) {
                record("ord-" + i, 0, 1_000);
                file.append("ord-").append(i).append(",1000\n");
            }

            ReconRunSummary summary = run(file);

            assertThat(summary.matched()).as("%d행", rows).isEqualTo(rows);
            assertThat(summary.pending()).as("%d행", rows).isZero();
        }
    }

    @Test
    @DisplayName("읽는 도중 쌓인 기록은 이번 대사에 섞이지 않고, 다시 돌리면 반영된다")
    void seesOnePointInTime() {
        StringBuilder file = header();
        for (int i = 1; i <= 5; i++) {
            record("ord-" + i, 0, 1_000);
            file.append("ord-").append(i).append(",1000\n");
        }
        // 다른 커넥션에서 커밋한다. 이미 읽은 주문의 취소와 새 주문의 승인이 함께 들어온다
        AFTER_FIRST_READ.set(() -> CompletableFuture.runAsync(() -> {
            record("ord-1", 1, -400);
            record("late", 0, 2_000);
        }).join());

        ReconRunSummary during = run(file);

        assertThat(AFTER_FIRST_READ.get()).as("끼어들기가 실제로 실행됐는지").isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM internal_records", Long.class)).isEqualTo(7L);
        assertThat(during.matched()).isEqualTo(5);
        assertThat(during.pending()).isZero();

        run(file);

        assertThat(resultOf("ord-1")).containsExactly("AMOUNT_MISMATCH");
        assertThat(resultOf("late")).containsExactly("INTERNAL_ONLY");
    }

    private static StringBuilder header() {
        return new StringBuilder("orderNo,amount\n");
    }

    private void record(String orderNo, int seq, long amount) {
        jdbc.update("INSERT INTO internal_records (order_no, seq, amount, trade_date, recorded_at) VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))",
                orderNo, seq, amount, DAY.toString());
    }

    private ReconRunSummary run(StringBuilder file) {
        return admin.run(DAY, new ByteArrayInputStream(file.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private List<String> resultOf(String orderNo) {
        return jdbc.queryForList("SELECT result FROM reconciliation_results WHERE order_no = ?", String.class, orderNo);
    }
}
