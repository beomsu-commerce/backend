package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.catalog.CatalogException;
import com.beomsu.becommerce.inventory.InventoryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 상품과 재고 예외의 HTTP 상태(ADR-100). 상태표는 order에 있고 상품, 찜, 쇼츠는 order에 의존하지 않는다.
 * 그래서 이 표만 고친 PR에서는 그 모듈들의 통합 시험이 돌지 않아 여기서 고정한다.
 */
class CatalogInventoryErrorStatusTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("없는 상품은 404다")
    void productNotFoundIs404() {
        assertThat(handler.handleDomain(CatalogException.productNotFound(1L)).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("재고 부족은 409다")
    void outOfStockIs409() {
        assertThat(handler.handleDomain(InventoryException.outOfStock(1L)).getStatusCode().value()).isEqualTo(409);
    }
}
