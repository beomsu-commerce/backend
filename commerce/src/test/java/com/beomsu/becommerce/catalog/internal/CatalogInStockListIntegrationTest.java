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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 검색어 없는 목록과 패싯의 품절 제외를 실제 MySQL 질의로 본다(#612). */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("카탈로그 목록 · 패싯 — inStock 이면 품절을 빼고, 재고 행이 없는 상품은 남긴다")
class CatalogInStockListIntegrationTest {

    /** 시드와 겹치지 않는 종류 이름으로 이 테스트의 상품만 좁힌다. */
    private static final String TYPE = "InStockProbe";
    private static final long SOLD_OUT = 9_612_001L;
    private static final long STOCKED = 9_612_002L;
    private static final long NO_STOCK_ROW = 9_612_003L;

    @DynamicPropertySource
    static void datasourceAndRedis(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CatalogInStockList");
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        insert(SOLD_OUT, "c", 300, "black");
        insert(STOCKED, "a", 100, "black");
        insert(NO_STOCK_ROW, "b", 200, "white");
        jdbc.update("INSERT IGNORE INTO stock (product_id, quantity, version) VALUES (?, 0, 0), (?, 5, 0)",
                SOLD_OUT, STOCKED);
    }

    private void insert(long id, String name, long price, String colour) {
        jdbc.update("INSERT IGNORE INTO products (product_id, name, price, product_type, colour_code, colour_name) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, name, price, TYPE, colour, colour);
    }

    @Test
    @DisplayName("목록: 품절만 빠지고 총수도 같이 줄며, 정렬과 쪽 나누기가 그대로 먹는다")
    void list() {
        for (String sort : new String[]{"newest", "price_asc", "price_desc", "name"}) {
            JsonNode page = get("/api/v1/products?productType=" + TYPE + "&inStock=true&sort=" + sort);
            assertThat(ids(page)).as(sort).containsExactlyInAnyOrder(STOCKED, NO_STOCK_ROW);
            assertThat(page.get("totalElements").asLong()).isEqualTo(2);
        }
        JsonNode second = get("/api/v1/products?productType=" + TYPE + "&inStock=true&sort=price_asc&page=1&size=1");
        assertThat(ids(second)).containsExactly(NO_STOCK_ROW);
        assertThat(second.get("totalPages").asInt()).isEqualTo(2);

        assertThat(get("/api/v1/products?productType=" + TYPE + "&inStock=false").get("totalElements").asLong())
                .isEqualTo(3);
    }

    @Test
    @DisplayName("패싯: 품절을 빼고 세고, inStock 없는 요청의 캐시와 섞이지 않는다")
    void facets() {
        assertThat(count(get("/api/v1/products/facets?productType=" + TYPE), "colours", "black")).isEqualTo(2);

        JsonNode inStock = get("/api/v1/products/facets?productType=" + TYPE + "&inStock=true");
        assertThat(count(inStock, "colours", "black")).isEqualTo(1);
        assertThat(count(inStock, "colours", "white")).isEqualTo(1);
        assertThat(count(get("/api/v1/products/facets?colour=black&inStock=true"), "productTypes", TYPE))
                .isEqualTo(1);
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
