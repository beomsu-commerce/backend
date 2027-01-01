package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.beomsu.becommerce.catalog.internal.Product;
import com.beomsu.becommerce.catalog.internal.ProductRepository;
import com.beomsu.becommerce.inventory.StockLevels;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 후보 자르기의 대가를 고정한다 — 조건에 맞는 상품이 관련도 500위 밖이면 보이지 않는다(#244). */
class CandidateFilteringTest {

    @Test
    @DisplayName("조건에 맞는 상품이 상위 500개 밖에 있으면 결과에서 빠진다")
    void losesMatchesBeyondCandidateCap() {
        // 엔진은 1,000개를 찾는다. 대분류 kids 는 501위부터 뒤에만 있다
        List<Long> ranked = new ArrayList<>();
        for (long id = 1; id <= 1000; id++) {
            ranked.add(id);
        }
        ProductSearch text = new ProductSearch() {
            public SearchPage search(String query, int page, int size) {
                int from = Math.min(page * size, ranked.size());
                return new SearchPage(ranked.subList(from, Math.min(from + size, ranked.size())), ranked.size());
            }
            public String engine() { return "test"; }
            public boolean ranksByRelevance() { return true; }
        };
        ProductRepository products = mock(ProductRepository.class);
        when(products.findAllById(anyIterable())).thenAnswer(inv -> {
            List<Product> out = new ArrayList<>();
            for (Object o : (Iterable<?>) inv.getArgument(0)) {
                long id = (Long) o;
                out.add(Product.of(id, "상품" + id, 10_000L, id > 500 ? "kids" : "ladieswear", "설명", "img", "브랜드",
                        false, Instant.parse("2026-09-01T00:00:00Z")));
            }
            return out;
        });
        StockLevels stock = mock(StockLevels.class);
        when(stock.quantitiesOf(anyCollection())).thenReturn(Map.of());

        SearchFilters kids = new SearchFilters("kids", null, null, null, null, null, false);
        ProductSearch.SearchPage page = new CandidateFiltering(products, stock).filter(text, "dress", kids, 0, 20);

        assertThat(page.total()).isZero();   // 정답은 500개다
    }

    @Test
    @DisplayName("재고 조건을 켜면 재고 행이 없는 상품은 품절로 보고 뺀다")
    void inStockFilterDropsProductsWithoutStockRow() {
        ProductSearch text = new ProductSearch() {
            public SearchPage search(String query, int page, int size) {
                return new SearchPage(List.of(1L, 2L), 2);
            }
            public String engine() { return "test"; }
            public boolean ranksByRelevance() { return true; }
        };
        ProductRepository products = mock(ProductRepository.class);
        when(products.findAllById(anyIterable()))
                .thenReturn(List.of(Product.of(1L, "상품1", 10_000L), Product.of(2L, "상품2", 10_000L)));
        StockLevels stock = mock(StockLevels.class);
        when(stock.quantitiesOf(anyCollection())).thenReturn(Map.of(2L, 3));   // 1 은 행이 없다

        SearchFilters inStockOnly = new SearchFilters(null, null, null, null, null, null, true);
        ProductSearch.SearchPage page = new CandidateFiltering(products, stock).filter(text, "dress", inStockOnly, 0, 20);

        assertThat(page.ids()).containsExactly(2L);
    }
}
