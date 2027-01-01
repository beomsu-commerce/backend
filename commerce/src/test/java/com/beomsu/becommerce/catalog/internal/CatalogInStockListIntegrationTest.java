package com.beomsu.becommerce.catalog.internal;

import com.beomsu.becommerce.testsupport.SharedContainers;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 검색어 없는 목록과 패싯의 품절 제외를 실제 MySQL 질의로 본다(#612). */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("카탈로그 목록 · 패싯 — inStock 이면 품절과 재고 행이 없는 상품을 뺀다")
class CatalogInStockListIntegrationTest {

    /** 시드와 겹치지 않는 종류 이름으로 이 테스트의 상품만 좁힌다. */
    private static final String TYPE = "InStockProbe";
    private static final String MATRIX_TYPE = "InStockMatrix";
    private static final long SOLD_OUT = 9_612_001L;
    private static final long STOCKED = 9_612_002L;
    private static final long NO_STOCK_ROW = 9_612_003L;
    private static final long STOCKED_SECOND = 9_612_004L;

    @DynamicPropertySource
    static void datasourceAndRedis(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CatalogInStockList");
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ProductRepository products;

    @BeforeEach
    void seed() {
        insert(SOLD_OUT, "c", 300, "black");
        insert(STOCKED, "a", 100, "black");
        insert(NO_STOCK_ROW, "b", 200, "white");
        // 남는 상품이 둘이어야 정렬 방향과 둘째 쪽을 본다. 가격과 이름 순서가 STOCKED 와 반대다
        insert(STOCKED_SECOND, "0", 400, "black");
        jdbc.update("INSERT IGNORE INTO stock (product_id, quantity, version) VALUES (?, 0, 0), (?, 5, 0), (?, 3, 0)",
                SOLD_OUT, STOCKED, STOCKED_SECOND);
    }

    private void insert(long id, String name, long price, String colour) {
        jdbc.update("INSERT IGNORE INTO products (product_id, name, price, product_type, colour_code, colour_name) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, name, price, TYPE, colour, colour);
    }

    @Test
    @DisplayName("목록: 품절과 행 없는 상품이 빠지고 총수도 같이 줄며, 정렬과 쪽 나누기가 그대로 먹는다")
    void list() {
        for (String sort : new String[]{"newest", "price_asc", "price_desc", "name"}) {
            JsonNode page = get("/api/v1/products?productType=" + TYPE + "&inStock=true&sort=" + sort);
            List<Long> expected = ids(get("/api/v1/products?productType=" + TYPE + "&sort=" + sort));
            expected.remove(SOLD_OUT);
            expected.remove(NO_STOCK_ROW);
            assertThat(ids(page)).as(sort).hasSize(2).containsExactlyElementsOf(expected);
            assertThat(page.get("totalElements").asLong()).isEqualTo(2);
        }
        // 위의 비교는 두 질의가 같은 정렬 코드를 지나므로, 방향은 값으로 한 번 더 본다
        assertThat(inStockIds("price_asc")).containsExactly(STOCKED, STOCKED_SECOND);
        assertThat(inStockIds("price_desc")).containsExactly(STOCKED_SECOND, STOCKED);
        assertThat(inStockIds("name")).containsExactly(STOCKED_SECOND, STOCKED);   // "0" < "a"
        assertThat(inStockIds("newest")).containsExactly(STOCKED_SECOND, STOCKED);
        JsonNode second = get("/api/v1/products?productType=" + TYPE + "&inStock=true&sort=price_asc&page=1&size=1");
        assertThat(ids(second)).containsExactly(STOCKED_SECOND);
        assertThat(second.get("totalPages").asInt()).isEqualTo(2);

        assertThat(get("/api/v1/products?productType=" + TYPE + "&inStock=false").get("totalElements").asLong())
                .isEqualTo(4);
    }

    @Test
    @DisplayName("패싯: 품절을 빼고 세고, inStock 없는 요청의 캐시와 섞이지 않는다")
    void facets() {
        assertThat(count(get("/api/v1/products/facets?productType=" + TYPE), "colours", "black")).isEqualTo(3);

        JsonNode inStock = get("/api/v1/products/facets?productType=" + TYPE + "&inStock=true");
        assertThat(count(inStock, "colours", "black")).isEqualTo(2);
        assertThat(count(inStock, "colours", "white")).isZero();
        assertThat(count(get("/api/v1/products/facets?colour=black&inStock=true"), "productTypes", TYPE))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("필터 조합마다 품절 제외 질의 셋이, 품절을 거르지 않는 목록에서 재고가 있는 것만 남긴 것과 같다")
    void sameFiltersAsTheUnfilteredQuery() {
        seedEveryCombination();
        Set<Long> stocked = new HashSet<>(jdbc.queryForList(
                "SELECT product_id FROM stock WHERE quantity > 0", Long.class));
        Pageable all = PageRequest.of(0, 10_000);

        for (int bits = 0; bits < 128; bits++) {
            String category = on(bits, 1) ? "probe-a" : null;
            String subcategory = on(bits, 2) ? "probe-b" : null;
            String colour = on(bits, 4) ? "probe-c" : null;
            String type = on(bits, 8) ? MATRIX_TYPE : null;
            Long min = on(bits, 16) ? 300L : null;
            Long max = on(bits, 32) ? 300L : null;
            Boolean featured = on(bits, 64) ? true : null;
            String filters = Arrays.asList(category, subcategory, colour, type, min, max, featured).toString();

            List<Product> expected = available(products.search(
                    category, subcategory, colour, type, min, max, featured, all), stocked);
            Page<Product> actual = products.searchInStock(
                    category, subcategory, colour, type, min, max, featured, all);
            assertThat(actual.getContent()).as(filters).extracting(Product::getProductId)
                    .containsExactlyInAnyOrderElementsOf(expected.stream().map(Product::getProductId).toList());
            assertThat(actual.getTotalElements()).as(filters).isEqualTo(expected.size());

            assertThat(counts(products.colourFacetInStock(category, subcategory, type, min, max, featured)))
                    .as(filters).isEqualTo(countBy(available(products.search(
                            category, subcategory, null, type, min, max, featured, all), stocked), Product::getColourCode));
            assertThat(counts(products.typeFacetInStock(category, subcategory, colour, min, max, featured)))
                    .as(filters).isEqualTo(countBy(available(products.search(
                            category, subcategory, colour, null, min, max, featured, all), stocked), Product::getProductType));
        }
    }

    /** 값 다섯 가지의 맞음 · 안 맞음과 재고 네 가지(행 없음, 5, 0, -3)를 모두 섞은 상품 128개. */
    private void seedEveryCombination() {
        for (int i = 0; i < 128; i++) {
            long id = 9_613_000L + i;
            String colour = on(i, 4) ? "probe-c" : "probe-other";
            jdbc.update("INSERT IGNORE INTO products (product_id, name, price, product_type, colour_code, colour_name, "
                            + "category_code, subcategory_code, featured) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, "matrix " + i, 200 + 100 * (i % 3), MATRIX_TYPE, colour, colour,
                    on(i, 1) ? "probe-a" : "probe-other", on(i, 2) ? "probe-b" : "probe-other", on(i, 8));
            int stock = i >> 5;
            if (stock > 0) {
                jdbc.update("INSERT IGNORE INTO stock (product_id, quantity, version) VALUES (?, ?, 0)",
                        id, new int[]{5, 0, -3}[stock - 1]);
            }
        }
    }

    private static boolean on(int bits, int bit) {
        return (bits & bit) != 0;
    }

    private static List<Product> available(Page<Product> page, Set<Long> stocked) {
        return page.stream().filter(product -> stocked.contains(product.getProductId())).toList();
    }

    private static Map<String, Long> countBy(List<Product> products, Function<Product, String> axis) {
        return products.stream().filter(product -> axis.apply(product) != null)
                .collect(Collectors.groupingBy(axis, Collectors.counting()));
    }

    /** 이름이 둘인 코드는 줄이 나뉘므로 코드로 합친다. */
    private static Map<String, Long> counts(List<FacetCount> facet) {
        return facet.stream().collect(Collectors.groupingBy(FacetCount::getCode,
                Collectors.summingLong(FacetCount::getCount)));
    }

    private List<Long> inStockIds(String sort) {
        return ids(get("/api/v1/products?productType=" + TYPE + "&inStock=true&sort=" + sort));
    }

    private JsonNode get(String url) {
        return rest.getForEntity(url, JsonNode.class).getBody();
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("productId").asLong()));
        return ids;
    }

    private static long count(JsonNode facets, String axis, String code) {
        for (JsonNode value : facets.get(axis)) {
            if (value.get("code").asText().equals(code)) {
                return value.get("count").asLong();
            }
        }
        return 0;
    }
}
