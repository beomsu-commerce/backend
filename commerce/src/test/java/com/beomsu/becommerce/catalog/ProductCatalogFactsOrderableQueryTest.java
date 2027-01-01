package com.beomsu.becommerce.catalog;

import com.beomsu.becommerce.catalog.internal.CatalogQueryService;
import com.beomsu.becommerce.catalog.internal.Product;
import com.beomsu.becommerce.catalog.internal.ProductRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 주문 생성이 줄마다 읽는 조회(ADR-100)는 주문의 트랜잭션에 합류해, 이미 읽은 상품을 다시 묻지 않는다. */
@DataJpaTest(showSql = false, properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.datasource.url=jdbc:h2:mem:orderable-query;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = ProductCatalogFactsOrderableQueryTest.TestApp.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProductCatalogFactsOrderableQueryTest {

    @TestConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = Product.class)
    @EnableJpaRepositories(basePackageClasses = ProductRepository.class)
    @Import(ProductCatalogFacts.class)
    static class TestApp {
    }

    @MockitoBean
    CatalogQueryService catalogQueryService;

    @Autowired
    ProductCatalogFacts facts;

    @Autowired
    ProductRepository products;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @Test
    @DisplayName("한 트랜잭션에서 같은 상품을 두 번 읽어도 질의는 한 번이다")
    void sameProductTwiceInOneTransactionQueriesOnce() {
        products.save(Product.of(1L, "상품A", 10_000L, null, null, null, null, false, Instant.EPOCH));
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(facts.findOrderable(1L))
                    .contains(new ProductCatalogFacts.OrderableProduct("상품A", 10_000L, 1L));
            assertThat(facts.findOrderable(1L)).isPresent();
        });

        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("입점 판매자의 상품은 그 판매자 번호를 넘긴다")
    void passesSellerOfProduct() {
        Product product = Product.of(2L, "상품B", 5_000L, null, null, null, null, false, Instant.EPOCH);
        ReflectionTestUtils.setField(product, "sellerId", 7L);   // 기본값 1과 구별되게
        products.save(product);

        assertThat(facts.findOrderable(2L))
                .contains(new ProductCatalogFacts.OrderableProduct("상품B", 5_000L, 7L));
    }
}
