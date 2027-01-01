package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.beomsu.becommerce.RepoRoot;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.event.ConsumerStoppedEvent;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** 색인기가 한 묶음에 막힌 시간 지표(#625). 경보 {@code CatalogIndexerStalled} 가 이 값을 본다. */
class EngineIndexerStallTest {

    private static final String METRIC = "catalog.search.indexer.stalled.seconds";
    private static final String GROUP = "catalog-search-engine-indexer";

    private Instant now = Instant.parse("2027-01-01T00:00:00Z");
    private final Clock clock = new Clock() {
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return now;
        }
    };

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://es");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final EngineIndexer indexer = new EngineIndexer(new CatalogDocs(null) {
        @Override
        public List<LuceneProductSearch.Doc> byIds(Collection<Long> ids) {
            return List.of();                                   // 지워진 상품이라 delete 를 보낸다
        }
    }, registry, builder, "products", clock);

    private static List<ConsumerRecord<String, String>> batchAt(long offset) {
        return List.of(new ConsumerRecord<>("catalog.change", 0, offset, "7", "{}"));
    }

    private void engineDown(int times) {
        server.expect(ExpectedCount.times(times), requestTo("http://es/_bulk"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
    }

    private void engineUp() {
        server.expect(requestTo("http://es/_bulk"))
                .andRespond(withSuccess("{\"errors\":false,\"items\":[]}", MediaType.APPLICATION_JSON));
    }

    private void fail(long offset) {
        assertThatThrownBy(() -> indexer.on(batchAt(offset))).isInstanceOf(RestClientException.class);
    }

    private double stalled() {
        return registry.get(METRIC).gauge().value();
    }

    private void pass(long seconds) {
        now = now.plus(Duration.ofSeconds(seconds));
    }

    @Test
    @DisplayName("처음 실패한 때부터 잰다. 같은 묶음이 다시 실패해도 시작은 그대로고, 성공하면 0 이다")
    void measuresFromFirstFailureUntilSuccess() throws Exception {
        engineDown(2);
        engineUp();
        assertThat(stalled()).isZero();

        fail(0);
        assertThat(stalled()).isZero();
        pass(200);
        fail(0);
        pass(101);
        assertThat(stalled()).isEqualTo(301);

        indexer.on(batchAt(0));
        pass(60);
        assertThat(stalled()).isZero();
    }

    @Test
    @DisplayName("다른 묶음이 오면 앞 묶음의 시간은 버리고 새로 잰다")
    void restartsWhenBatchChanges() {
        engineDown(2);
        fail(0);
        pass(400);

        fail(5);
        assertThat(stalled()).isZero();
        pass(10);
        assertThat(stalled()).isEqualTo(10);
    }

    private static ConsumerStoppedEvent stoppedEvent(String groupId, ConsumerStoppedEvent.Reason reason) {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.getGroupId()).thenReturn(groupId);
        return new ConsumerStoppedEvent(container, container, reason);
    }

    @Test
    @DisplayName("색인기 컨테이너가 정상으로 멈추면 0, 오류로 멈추면 처음 실패한 때부터 계속 잰다")
    void onlyNormalStopClearsTheStall() {
        engineDown(1);
        fail(0);
        pass(100);

        indexer.stopped(stoppedEvent(GROUP, ConsumerStoppedEvent.Reason.AUTH));
        pass(1);
        assertThat(stalled()).isEqualTo(101);

        indexer.stopped(stoppedEvent(GROUP, ConsumerStoppedEvent.Reason.NORMAL));
        assertThat(stalled()).isZero();
    }

    @Test
    @DisplayName("다른 그룹의 컨테이너가 멈춘 것은 보지 않는다")
    void ignoresOtherContainers() {
        indexer.stopped(stoppedEvent("other", ConsumerStoppedEvent.Reason.AUTH));
        pass(10);
        assertThat(stalled()).isZero();

        engineDown(1);
        fail(0);
        pass(10);
        indexer.stopped(stoppedEvent("other", ConsumerStoppedEvent.Reason.NORMAL));
        assertThat(stalled()).isEqualTo(10);
    }

    @Test
    @DisplayName("시계가 뒤로 가도 0 아래로 내려가지 않는다")
    void neverNegative() {
        engineDown(1);
        fail(0);
        pass(-30);

        assertThat(stalled()).isZero();
    }

    @Test
    @DisplayName("경보 규칙이 찾는 이름으로 노출한다")
    void exposesTheNameTheAlertRuleReads() throws IOException {
        assertThat(registry.scrape()).contains("\ncatalog_search_indexer_stalled_seconds ");
        assertThat(Files.readString(RepoRoot.resolve("monitoring/alert-rules.yml")))
                .contains("expr: catalog_search_indexer_stalled_seconds > 300");
    }
}
