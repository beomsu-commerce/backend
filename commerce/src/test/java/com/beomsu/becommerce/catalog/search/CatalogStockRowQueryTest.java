package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.beomsu.becommerce.catalog.internal.FacetCount;
import com.beomsu.becommerce.catalog.internal.Product;
import com.beomsu.becommerce.catalog.internal.ProductRepository;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

/** stock 표를 직접 읽는 SQL(품절 제외 질의 셋, 색인 행)이 재고 행 없는 상품을 품절로 보는지(#623). */
@DataJpaTest(showSql = false, properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.url=jdbc:h2:mem:stock-row-query;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = CatalogStockRowQueryTest.TestApp.class)
class CatalogStockRowQueryTest {

    private static final long STOCKED = 1L;
    private static final long SOLD_OUT = 2L;
    private static final long NO_STOCK_ROW = 3L;

    @TestConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackages = {"com.beomsu.becommerce.catalog.internal", "com.beomsu.becommerce.inventory.internal"})
    @EnableJpaRepositories(basePackageClasses = ProductRepository.class)
    static class TestApp {
    }

    @Autowired
    ProductRepository products;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    NamedParameterJdbcTemplate named;

    @BeforeEach
    void seed() {
        for (long id : new long[]{STOCKED, SOLD_OUT, NO_STOCK_ROW}) {
            jdbc.update("INSERT INTO products (product_id, name, price, product_type, colour_code, colour_name, "
                    + "featured, seller_id, created_at) VALUES (?, ?, 100, 'Dress', 'black', 'Black', false, 1, "
                    + "CURRENT_TIMESTAMP)", id, "p" + id);
        }
        jdbc.update("INSERT INTO stock (product_id, quantity, version) VALUES (?, 5, 0), (?, 0, 0)",
                STOCKED, SOLD_OUT);
    }

    @Test
    @DisplayName("품절 제외 목록과 패싯: 재고 있는 상품만 남는다")
    void inStockQueriesDropProductsWithoutStockRow() {
        Page<Product> page = products.searchInStock(null, null, null, null, null, null, null,
                PageRequest.of(0, 10));
        assertThat(page.getContent()).extracting(Product::getProductId).containsExactly(STOCKED);
        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(products.colourFacetInStock(null, null, null, null, null, null))
                .extracting(FacetCount::getCount).containsExactly(1L);
        assertThat(products.typeFacetInStock(null, null, null, null, null, null))
                .extracting(FacetCount::getCount).containsExactly(1L);
    }

    @Test
    @DisplayName("색인 행: 재고 행이 없는 상품은 품절로 색인한다")
    void indexRowTreatsMissingStockAsSoldOut() {
        CatalogDocs docs = new CatalogDocs(named);

        assertThat(docs.byIds(List.of(STOCKED, SOLD_OUT, NO_STOCK_ROW)))
                .extracting(LuceneProductSearch.Doc::productId, LuceneProductSearch.Doc::inStock)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(STOCKED, true),
                        org.assertj.core.groups.Tuple.tuple(SOLD_OUT, false),
                        org.assertj.core.groups.Tuple.tuple(NO_STOCK_ROW, false));
    }
}
