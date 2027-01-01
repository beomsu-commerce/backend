/**
 * 카탈로그(catalog) 모듈. 상품, 카테고리, 리뷰, 패싯, 검색을 소유한다(ADR-100).
 *
 * <p>밖에 내주는 것은 루트의 {@code ProductCatalogFacts}와 {@code CatalogException}뿐이다. 상품 엔티티와
 * 리포지토리는 {@code internal}에 둬 다른 모듈이 가격을 고치지 못하게 한다(ADR-018).
 *
 * <p>재고 수량은 {@code inventory} 모듈의 {@code StockLevels}로 읽는다. {@code order}에는 의존하지 않는다.
 */
@org.springframework.modulith.ApplicationModule(
        allowedDependencies = { "shared", "inventory" }
)
package com.beomsu.becommerce.catalog;
