package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.util.backoff.BackOffExecution;

/**
 * 색인기를 실제 리스너 컨테이너와 오류 처리기로 돌린다(#615). 브로커는 {@link MockConsumer}, 엔진은 대역 HTTP 서버다.
 * 커밋한 오프셋은 "여기까지는 색인에 반영했거나 버리기로 했다"는 뜻이라 그것을 본다.
 */
class EngineIndexerRetryTest {

    private static final TopicPartition PARTITION = new TopicPartition("catalog.change", 0);
    private static final String OK = "{\"errors\":false,\"items\":[]}";
    private static final Pattern ID = Pattern.compile("\\{\"index\":\\{[^}]*\"_id\":\"(\\d+)\"");

    /** bulk 본문을 받아 상태 코드를 정한다. 200 이면 본문의 문서를 반영한 것으로 적는다. */
    private volatile Function<String, Integer> engine = body -> 200;
    private volatile String answer = OK;
    private volatile Error databaseError;                                 // 있으면 상품을 읽다가 던진다
    private final AtomicInteger reads = new AtomicInteger();
    private final Set<String> applied = ConcurrentHashMap.newKeySet();
    private final AtomicInteger requests = new AtomicInteger();
    private final Map<TopicPartition, Long> committed = new ConcurrentHashMap<>();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private HttpServer server;

    private final MockConsumer<Object, Object> consumer = new MockConsumer<>("earliest") {
        @Override
        public ConsumerRecords<Object, Object> poll(Duration timeout) {
            try {
                Thread.sleep(5);                                  // 빈 poll 로 CPU 를 돌리지 않는다
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.poll(timeout);
        }

        @Override
        public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout) {
            offsets.forEach((tp, o) -> committed.put(tp, o.offset()));
            super.commitSync(offsets, timeout);
        }
    };

    @BeforeEach
    void startEngine() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_bulk", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.incrementAndGet();
            int status = engine.apply(body);
            if (status == 200) {
                ID.matcher(body).results().forEach(m -> applied.add(m.group(1)));
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopEngine() {
        server.stop(0);
    }

    private ApplicationContextRunner app() {
        CatalogDocs docs = new CatalogDocs(null) {
            @Override
            public List<LuceneProductSearch.Doc> byIds(Collection<Long> ids) {
                reads.incrementAndGet();
                if (databaseError != null) {
                    throw databaseError;
                }
                return ids.stream().map(id -> new LuceneProductSearch.Doc(
                        id, "name", "type", "description", "category", null, "black", 1_000L, true)).toList();
            }
        };
        ConsumerFactory<Object, Object> consumers = new ConsumerFactory<>() {
            @Override
            public Consumer<Object, Object> createConsumer(String groupId, String prefix, String suffix) {
                return consumer;
            }

            @Override
            public Consumer<Object, Object> createConsumer(String groupId, String prefix, String suffix,
                                                          Properties properties) {
                return consumer;
            }

            @Override
            public Map<String, Object> getConfigurationProperties() {
                return Map.of(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");     // 앱의 설정과 같다
            }

            @Override
            public boolean isAutoCommit() {
                return false;
            }
        };
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
                .withPropertyValues("spring.profiles.active=kafka", "app.catalog.search.cdc.enabled=true",
                        "app.catalog.search.engine=elasticsearch",
                        "app.catalog.search.engine-url=http://127.0.0.1:" + server.getAddress().getPort())
                .withBean(CatalogDocs.class, () -> docs)
                .withBean(MeterRegistry.class, () -> registry)
                .withBean(ConsumerFactory.class, () -> consumers)
                .withUserConfiguration(EngineIndexer.class);
    }

    private void publish(AssertableApplicationContext context, String... keys) {
        assertThat(context).hasNotFailed();
        await().until(() -> !consumer.subscription().isEmpty());
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(PARTITION, 0L));
            consumer.rebalance(List.of(PARTITION));
            for (int i = 0; i < keys.length; i++) {
                consumer.addRecord(new ConsumerRecord<>(PARTITION.topic(), PARTITION.partition(), i, keys[i], "{}"));
            }
        });
    }

    @Test
    @DisplayName("엔진이 잠깐 끊긴 동안 오프셋을 넘기지 않고, 돌아오면 모두 반영한다")
    void keepsOffsetWhileEngineIsDownThenAppliesAll() {
        engine = body -> 503;
        app().run(context -> {
            publish(context, "1", "2", "3");
            await().until(() -> requests.get() > 0);

            await().during(Duration.ofMillis(1_500)).atMost(Duration.ofSeconds(3)).until(committed::isEmpty);
            engine = body -> 200;

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(committed).containsEntry(PARTITION, 3L));
            assertThat(applied).containsExactlyInAnyOrder("1", "2", "3");
            assertThat(registry.counter("catalog.search.indexer.rejected").count()).isZero();
        });
    }

    @Test
    @DisplayName("엔진이 끊긴 채 종료해도 막히지 않고 오프셋은 그대로다")
    void stopsWhileEngineIsDown() {
        engine = body -> 503;
        long[] closing = new long[1];
        app().run(context -> {
            publish(context, "1");
            await().until(() -> requests.get() > 0);
            Thread.sleep(1_500);                                  // 재시도 사이에서 기다리는 중에 닫는다
            closing[0] = System.nanoTime();
        });
        assertThat(Duration.ofNanos(System.nanoTime() - closing[0])).isLessThan(Duration.ofSeconds(5));
        assertThat(committed).isEmpty();
    }

    private double stalledSeconds() {
        return registry.get("catalog.search.indexer.stalled.seconds").gauge().value();
    }

    @Test
    @DisplayName("재시도 중에 파티션을 잃어도 같은 묶음을 계속 보내고, 성공하면 막힌 시간은 0 이다")
    void stallClearsAfterPartitionIsRevoked() {
        engine = body -> 503;
        app().run(context -> {
            publish(context, "1");
            await().atMost(Duration.ofSeconds(5)).until(() -> stalledSeconds() > 0);

            consumer.schedulePollTask(() -> consumer.rebalance(List.of()));     // 다른 인스턴스로 넘어갔다
            await().until(() -> consumer.assignment().isEmpty());
            int sent = requests.get();
            await().atMost(Duration.ofSeconds(10)).until(() -> requests.get() > sent);
            assertThat(stalledSeconds()).isPositive();

            engine = body -> 200;
            await().atMost(Duration.ofSeconds(10)).until(() -> stalledSeconds() == 0);
        });
    }

    @Test
    @DisplayName("막힌 채 컨테이너를 멈추면 막힌 시간이 계속 늘지 않고 0 이 된다")
    void stallClearsWhenContainerStops() {
        engine = body -> 503;
        app().run(context -> {
            publish(context, "1");
            await().atMost(Duration.ofSeconds(5)).until(() -> stalledSeconds() > 0);

            context.getBean(KafkaListenerEndpointRegistry.class).stop();

            await().atMost(Duration.ofSeconds(5)).until(() -> stalledSeconds() == 0);
        });
    }

    @Test
    @DisplayName("첫 시도에서 Error 가 나도 오프셋을 넘기지 않고 다시 시도하며, 회복하면 반영하고 0 이 된다")
    void errorOnFirstAttemptIsRetried() {
        databaseError = new NoClassDefFoundError("probe");
        app().run(context -> {
            publish(context, "1");
            await().atMost(Duration.ofSeconds(5)).until(() -> reads.get() > 0);
            assertRetriedUntilRecovered(() -> databaseError = null);
        });
    }

    @Test
    @DisplayName("503 뒤의 재시도에서 Error 가 나도 오프셋을 넘기지 않고, 회복하면 반영하고 0 이 된다")
    void errorDuringRetryIsRetried() {
        engine = body -> 503;
        app().run(context -> {
            publish(context, "1");
            await().atMost(Duration.ofSeconds(5)).until(() -> requests.get() > 0);
            databaseError = new NoClassDefFoundError("probe");
            engine = body -> 200;
            assertRetriedUntilRecovered(() -> databaseError = null);
        });
    }

    private void assertRetriedUntilRecovered(Runnable recover) {
        int before = reads.get();
        // 첫 재시도 간격 1초 뒤에도 커밋 없이 다시 읽는다
        await().atMost(Duration.ofSeconds(10)).until(() -> reads.get() > before && stalledSeconds() > 0);
        assertThat(committed).isEmpty();
        double stalled = stalledSeconds();
        await().atMost(Duration.ofSeconds(2)).until(() -> stalledSeconds() > stalled);

        recover.run();

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(committed).containsEntry(PARTITION, 1L));
        assertThat(applied).containsExactly("1");
        await().atMost(Duration.ofSeconds(2)).until(() -> stalledSeconds() == 0);
    }

    @Test
    @DisplayName("권한 오류로 컨슈머가 멈추면 보내던 묶음이 없어도 멈춘 때부터 잰다")
    void stallStartsWhenConsumerStopsOnAuthorizationError() {
        app().run(context -> {
            assertThat(context).hasNotFailed();
            await().until(() -> !consumer.subscription().isEmpty());
            assertThat(stalledSeconds()).isZero();

            consumer.setPollException(new TopicAuthorizationException("probe"));

            await().atMost(Duration.ofSeconds(5)).until(() -> stalledSeconds() > 0);
        });
    }

    @Test
    @DisplayName("Lucene 기본 구성에서는 색인기도 막힘 지표도 없다")
    void noStallMetricWithLucene() {
        app().withPropertyValues("app.catalog.search.engine=lucene").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(EngineIndexer.class);
            assertThat(registry.find("catalog.search.indexer.stalled.seconds").gauge()).isNull();
        });
    }

    @Test
    @DisplayName("키를 읽지 못하는 레코드 하나는 세고 넘기며 나머지는 반영한다")
    void unreadableKeyDoesNotBlockTheRest() {
        app().run(context -> {
            publish(context, "1", "not-a-number", "3");

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(committed).containsEntry(PARTITION, 3L));
            assertThat(applied).containsExactlyInAnyOrder("1", "3");
            assertThat(registry.counter("catalog.search.indexer.rejected").count()).isEqualTo(1.0);
        });
    }

    @Test
    @DisplayName("재시도에는 횟수와 시간의 끝이 없고 간격은 30초를 넘지 않는다")
    void retriesForever() {
        BackOffExecution retries = EngineIndexer.retryBackOff().start();

        for (int i = 0; i < 100_000; i++) {
            assertThat(retries.nextBackOff()).isNotEqualTo(BackOffExecution.STOP).isBetween(1_000L, 30_000L);
        }
    }

    @Test
    @DisplayName("답의 모양이 달라 난 예외도 다시 시도하고, 읽지 못한 키는 재시도해도 한 번만 센다")
    void unexpectedAnswerIsRetriedAndCountedOnce() {
        answer = "{\"errors\":true,\"items\":{}}";               // 목록이 아니라 ClassCastException 이 난다
        app().run(context -> {
            publish(context, "1", "not-a-number", "3");
            await().until(() -> requests.get() > 1);
            assertThat(committed).isEmpty();
            answer = OK;

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(committed).containsEntry(PARTITION, 3L));
            assertThat(registry.counter("catalog.search.indexer.rejected").count()).isEqualTo(1.0);
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413})
    @DisplayName("문서 하나 때문에 요청 전체가 거절되면 그 문서만 세고 넘긴다")
    void oneBadDocumentDoesNotBlockTheRest(int status) {
        engine = body -> body.contains("\"_id\":\"3\"") ? status : 200;
        app().run(context -> {
            publish(context, "1", "2", "3", "4", "5");

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(committed).containsEntry(PARTITION, 5L));
            assertThat(applied).containsExactlyInAnyOrder("1", "2", "4", "5");
            assertThat(registry.counter("catalog.search.indexer.rejected").count()).isEqualTo(1.0);
        });
    }

    @Test
    @DisplayName("색인기의 재시도 설정은 다른 리스너가 쓰는 기본 공장에 닿지 않는다")
    void otherListenersKeepTheDefaultFactory() {
        app().run(context -> assertThat(context)
                .hasBean("kafkaListenerContainerFactory")
                .doesNotHaveBean(CommonErrorHandler.class));
    }
}
