package com.beomsu.becommerce.catalog.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.kafka.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * 상품·재고 변경(CDC)을 받아 ES·OpenSearch 색인에 반영한다(#246).
 *
 * <p>색인이 하나라 <b>색인기도 하나면 된다</b>. 인스턴스가 여럿이어도 같은 그룹이라 변경마다 한 인스턴스만 받는다.
 * Lucene 과 다른 점이 이것이다({@link LuceneChangeListener} 는 인스턴스마다 전부 받는다).
 *
 * <p>검색에 보이는 것은 엔진의 다음 refresh(매핑 기본 1초) 뒤다. {@code refresh=wait_for} 를 걸지 않는다. 걸면 색인기가
 * refresh 를 기다리느라 변경이 몰릴 때 뒤가 밀린다.
 *
 * <p><b>실패를 둘로 나눈다</b>(#246 실측에서 드러났다).
 * <ul>
 *   <li><b>문서 하나가 거절됨(400 같은 4xx) · 키를 읽지 못함</b>: 다시 보내도 같은 답이다. 세고({@code catalog.search.indexer.rejected})
 *       넘긴다. 던지면 배치 전체가 재시도에 묶여 같은 배치의 다른 변경까지 늦는다</li>
 *   <li><b>엔진이 못 받음(연결 실패, 시간 초과, 5xx, 429, 인증·쓰기 차단·색인 없음)</b>: 던져서 컨테이너가 배치를 성공할 때까지
 *       다시 시도하게 한다(#615). 삼키면 색인이 조용히 낡는다</li>
 * </ul>
 * 본문은 UTF-8 바이트로 보낸다. 문자열로 주면 {@code application/x-ndjson} 에 문자셋이 없어 기본 문자셋으로 인코딩되고,
 * 설명에 비 ASCII 문자가 있는 상품이 ES 에서 JSON 파싱 오류로 거절됐다.
 */
@Component
@Profile("kafka")
@ConditionalOnExpression("${app.catalog.search.cdc.enabled:false} and ('${app.catalog.search.engine:lucene}' == 'elasticsearch'"
        + " or '${app.catalog.search.engine:lucene}' == 'opensearch')")
class EngineIndexer {

    private static final Logger log = LoggerFactory.getLogger(EngineIndexer.class);
    static final MediaType NDJSON = new MediaType("application", "x-ndjson", StandardCharsets.UTF_8);

    /** 재시도 간격은 1초에서 두 배씩 늘어 30초에서 멈춘다. */
    private static final long RETRY_FIRST_MS = 1_000;
    private static final long RETRY_MAX_MS = 30_000;

    /** 답 없는 엔진에 리스너가 묶이지 않게 하는 제한. 검색 제한 시간(300ms)은 bulk 에 짧다. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private final CatalogDocs docs;
    private final RestClient client;
    private final String index;
    private final ObjectMapper json = new ObjectMapper();
    private final Counter rejected;

    @Autowired
    EngineIndexer(CatalogDocs docs, MeterRegistry registry,
                  @Value("${app.catalog.search.engine-url:http://localhost:9200}") String engineUrl,
                  @Value("${app.catalog.search.index:products}") String index) {
        this(docs, registry, RestClient.builder().baseUrl(engineUrl).requestFactory(timeouts()), index);
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT);
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }

    EngineIndexer(CatalogDocs docs, MeterRegistry registry, RestClient.Builder client, String index) {
        this.docs = docs;
        this.client = client.build();
        this.index = index;
        this.rejected = Counter.builder("catalog.search.indexer.rejected").register(registry);
    }

    /**
     * 이 색인기만 쓰는 컨테이너 공장. 다른 리스너는 부트의 기본 공장과 기본 오류 처리기를 그대로 쓴다.
     */
    @Bean
    static ConcurrentKafkaListenerContainerFactory<Object, Object> catalogIndexerContainerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumers) {
        ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        configurer.configure(factory, consumers);
        factory.setCommonErrorHandler(retryUntilApplied());
        return factory;
    }

    /**
     * 던져진 묶음은 성공할 때까지 간격을 늘려 다시 보낸다. 그동안 오프셋은 그대로다. 기본 오류 처리기는 쉬지 않고 10번
     * 보낸 뒤 넘어가, 엔진이 잠깐 끊긴 사이의 변경을 잃었다(#615). 기다리는 동안에도 컨테이너가 파티션을 멈춘 채 poll 하고,
     * 가장 긴 간격이 {@code max.poll.interval.ms}(기본 5분)보다 짧아 기다리는 것 때문에 재조정이 나지는 않는다.
     */
    private static DefaultErrorHandler retryUntilApplied() {
        DefaultErrorHandler handler = new DefaultErrorHandler(retryBackOff());
        handler.setClassifications(Map.of(), true);          // 예외 종류를 가려 넘기지 않는다. 버릴 것은 리스너가 고른다
        handler.setRetryListeners(new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception e, int attempt) {
                // 묶음 리스너라 아래 것만 불린다
            }

            @Override
            public void failedDelivery(ConsumerRecords<?, ?> records, Exception e, int attempt) {
                log.warn("색인 반영 실패 — 다시 시도한다: 시도={} 레코드={} 원인={}",
                        attempt, records.count(), NestedExceptionUtils.getMostSpecificCause(e).toString());
            }
        });
        return handler;
    }

    /** 횟수와 전체 시간에 끝을 두지 않는다. 끝이 있으면 그 뒤의 변경을 다시 잃는다. */
    static BackOff retryBackOff() {
        ExponentialBackOff backOff = new ExponentialBackOff(RETRY_FIRST_MS, 2);
        backOff.setMaxInterval(RETRY_MAX_MS);
        return backOff;
    }

    @KafkaListener(topics = "${app.catalog.search.cdc.topic:catalog.change}",
            groupId = "catalog-search-engine-indexer", batch = "true",
            containerFactory = "catalogIndexerContainerFactory")
    void on(List<ConsumerRecord<String, String>> records) throws Exception {
        Set<Long> ids = new LinkedHashSet<>();
        List<ConsumerRecord<String, String>> unreadable = new ArrayList<>();
        for (ConsumerRecord<String, String> r : records) {
            try {
                ids.addAll(CatalogChangeKeys.productIds(List.of(r)));
            } catch (NumberFormatException e) {
                unreadable.add(r);
            }
        }
        List<Refused> refused = ids.isEmpty() ? List.of() : send(actions(ids));

        // 다시 시도하는 동안 같은 것을 거듭 세지 않게, 묶음이 끝난 뒤에 센다
        for (ConsumerRecord<String, String> r : unreadable) {
            rejected.increment();
            log.warn("변경 키를 읽지 못했다 — 넘긴다: {}-{}@{} key={}", r.topic(), r.partition(), r.offset(), r.key());
        }
        for (Refused r : refused) {
            rejected.increment();
            log.warn("색인이 문서를 거절했다 — 넘긴다: id={} status={} error={}", r.id(), r.status(), r.error());
        }
    }

    /** 상품 하나의 bulk 줄. 지금 DB 에 없으면 지운다. 두 번 보내도 결과가 같다. */
    private record Action(String id, String lines) {
    }

    private record Refused(Object id, int status, Object error) {
    }

    private List<Action> actions(Set<Long> ids) throws JsonProcessingException {
        List<Action> actions = new ArrayList<>();
        Set<Long> missing = new HashSet<>(ids);
        for (LuceneProductSearch.Doc d : docs.byIds(ids)) {
            missing.remove(d.productId());
            String id = Long.toString(d.productId());
            actions.add(new Action(id, json.writeValueAsString(Map.of("index", Map.of("_index", index, "_id", id)))
                    + '\n' + json.writeValueAsString(document(d)) + '\n'));
        }
        for (Long id : missing) {
            actions.add(new Action(Long.toString(id), json.writeValueAsString(
                    Map.of("delete", Map.of("_index", index, "_id", Long.toString(id)))) + '\n'));
        }
        return actions;
    }

    /**
     * bulk 를 보내고 거절된 문서를 돌려준다. 다시 보내면 나을 실패는 던진다.
     *
     * <p>요청 전체가 400·413 이면 어느 문서 탓인지 답에 없다. 반으로 나눠 다시 보내 그 문서만 남긴다.
     */
    private List<Refused> send(List<Action> actions) {
        StringBuilder bulk = new StringBuilder();
        actions.forEach(a -> bulk.append(a.lines()));
        Map<?, ?> res;
        try {
            res = client.post().uri("/_bulk").contentType(NDJSON)
                    .body(bulk.toString().getBytes(StandardCharsets.UTF_8)).retrieve().body(Map.class);
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status != 400 && status != 413) {
                throw e;
            }
            if (actions.size() == 1) {
                return List.of(new Refused(actions.get(0).id(), status, e.getResponseBodyAsString()));
            }
            int half = actions.size() / 2;
            List<Refused> refused = new ArrayList<>(send(actions.subList(0, half)));
            refused.addAll(send(actions.subList(half, actions.size())));
            return refused;
        }
        if (res == null || !(res.get("errors") instanceof Boolean errors)) {
            throw new IllegalStateException("색인 bulk 의 답이 아니다: " + res);
        }
        return errors ? checkItems((List<?>) res.get("items")) : List.of();
    }

    /** 다시 보내면 나을 실패가 있으면 던지고, 문서 자체가 거절된 것은 모아 돌려준다. */
    private static List<Refused> checkItems(List<?> items) {
        List<Refused> refused = new ArrayList<>();
        for (Object item : items) {
            Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) item).values().iterator().next();
            int status = ((Number) result.get("status")).intValue();
            if (status < 300 || (status == 404 && result.containsKey("result"))) {
                continue;                              // 성공, 또는 이미 없는 문서를 지움
            }
            if (engineUnavailable(status)) {
                throw new IllegalStateException("색인 bulk 재시도 필요: status " + status + " id " + result.get("_id"));
            }
            refused.add(new Refused(result.get("_id"), status, result.get("error")));
        }
        return refused;
    }

    /** 문서와 상관없는 실패. 인증(401), 쓰기 차단(403), 색인 없음(404), 시간 초과(408), 과부하(429), 서버 오류. */
    private static boolean engineUnavailable(int status) {
        return status == 401 || status == 403 || status == 404 || status == 408 || status == 429 || status >= 500;
    }

    /** {@code tools/search/products-index.json} 의 매핑과 같은 필드. */
    static Map<String, Object> document(LuceneProductSearch.Doc d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("product_id", d.productId());                      // 동점 정렬 키(#262)
        m.put("name", d.name());
        m.put("product_type", d.productType());
        m.put("description", d.description());
        m.put("category_code", d.categoryCode());
        m.put("subcategory_code", d.subcategoryCode());
        m.put("colour_code", d.colourCode());
        m.put("price", d.price());
        m.put("in_stock", d.inStock());
        m.put("product_type_kw", d.productType());
        return m;
    }
}
