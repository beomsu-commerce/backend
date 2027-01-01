package com.beomsu.becommerce.catalog.internal;

import com.beomsu.becommerce.catalog.search.FallbackProductSearch;
import com.beomsu.becommerce.catalog.search.LuceneProductSearch;
import com.beomsu.becommerce.catalog.search.ProductSearch;
import com.beomsu.becommerce.catalog.search.QueryRewriter;
import com.beomsu.becommerce.catalog.search.QueryRewriting;
import com.beomsu.becommerce.catalog.search.SearchFacets;
import com.beomsu.becommerce.catalog.search.SearchFilters;
import com.beomsu.becommerce.catalog.web.CatalogController;
import com.beomsu.becommerce.inventory.StockLevels;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 검색어 없는 목록 · 패싯의 품절 제외, 한도를 넘는 쪽, 늦게 들어온 색상 이름(#612). */
class CatalogListingGapsTest {

    /** 20개씩 이 쪽 번호면 시작 위치가 2^32 + 4 라, int 곱셈으로는 4번째 상품부터가 나온다. */
    private static final int WRAPPING_PAGE = 214_748_365;

    private final ProductRepository products = mock(ProductRepository.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final StockLevels stockLevels = mock(StockLevels.class);
    private final ProductReviewRepository reviews = mock(ProductReviewRepository.class);
    private final FacetCache facetCache = new FacetCache(new SimpleMeterRegistry(), Duration.ofSeconds(60), 100);
    private final QueryRewriting rewriting = mock(QueryRewriting.class);

    @BeforeEach
    void setUp() {
        when(rewriting.rewrite(any())).thenAnswer(inv ->
                new QueryRewriter.Rewritten(inv.getArgument(0), null, List.of(), false));
        when(products.search(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of()));
        when(products.searchInStock(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of()));
        when(products.findAllById(anyIterable())).thenAnswer(inv -> {
            List<Product> out = new ArrayList<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) {
                out.add(Product.of((Long) id, "dress " + id, 10_000L));
            }
            return out;
        });
    }

    private CatalogQueryService service(ProductSearch search) {
        return new CatalogQueryService(products, categories, stockLevels, reviews, facetCache, search, rewriting);
    }

    private void onlyColourRemains() {
        when(rewriting.rewrite(any()))
                .thenReturn(new QueryRewriter.Rewritten("", "black", List.of(), true));
    }

    @Test
    @DisplayName("검색어 없는 목록: inStock 이면 품절을 거르지 않는 목록 질의를 쓰지 않는다")
    void listHonoursInStock() {
        service(mock(ProductSearch.class)).products(null, null, null, null, null, null, null, true, "price_asc", 0, 20);

        verify(products, never()).search(any(), any(), any(), any(), any(), any(), any(), any());
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(products).searchInStock(any(), any(), any(), any(), any(), any(), any(), pageable.capture());
        assertThat(pageable.getValue().getSort()).isEqualTo(Sort.by(Sort.Order.asc("price"), Sort.Order.asc("product_id")));
    }

    @Test
    @DisplayName("검색어가 색상만 남아 목록으로 넘어가도 inStock 을 잃지 않는다")
    void colourOnlyQueryKeepsInStockInList() {
        onlyColourRemains();

        service(mock(ProductSearch.class)).products(null, "검정", null, null, null, null, null, true, null, 0, 20);

        verify(products, never()).search(any(), any(), any(), any(), any(), any(), any(), any());
        verify(products).searchInStock(any(), any(), eq("black"), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("검색어가 색상만 남아 DB 패싯으로 넘어가도 inStock 을 잃지 않는다")
    void colourOnlyQueryKeepsInStockInFacets() {
        onlyColourRemains();

        service(mock(ProductSearch.class)).facets("검정", null, null, null, null, null, true);

        verify(products).colourFacetInStock(any(), any(), any(), any(), any(), any());
        verify(products).typeFacetInStock(any(), any(), eq("black"), any(), any(), any());
        verify(products, never()).colourFacet(any(), any(), any(), any(), any(), any());
        verify(products, never()).typeFacet(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("검색어 없는 패싯 요청도 inStock 을 넘긴다")
    void facetEndpointWithoutQueryHonoursInStock() {
        new CatalogController(service(mock(ProductSearch.class)))
                .facets(null, true, null, null, null, null, null, null);

        verify(products).colourFacetInStock(any(), any(), any(), any(), any(), any());
        verify(products).typeFacetInStock(any(), any(), any(), any(), any(), any());
        verify(products, never()).colourFacet(any(), any(), any(), any(), any(), any());
        verify(products, never()).typeFacet(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("패싯 캐시: inStock 은 따로 담고, false 는 안 준 것과 같은 항목을 쓴다")
    void facetCacheSeparatesInStock() {
        CatalogQueryService service = service(mock(ProductSearch.class));

        service.listFacets(null, null, null, null, null, null, null);
        service.listFacets(null, null, null, null, null, null, true);
        service.listFacets(null, null, null, null, null, null, false);
        service.listFacets(null, null, null, null, null, null, true);

        verify(products, times(1)).colourFacet(any(), any(), any(), any(), any(), any());
        verify(products, times(1)).colourFacetInStock(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("패싯 캐시: 조건이 다른 요청은 값에 구분 문자나 null 이라는 글자가 있어도 서로의 결과를 받지 않는다")
    void differentFacetConditionsDoNotShareAnEntry() {
        // 각 질의가 받은 인자를 결과에 담아, 어느 조건으로 센 결과인지 드러낸다
        when(products.colourFacet(any(), any(), any(), any(), any(), any())).thenAnswer(inv ->
                List.of(colour("type=" + inv.getArgument(2), "x")));
        when(products.typeFacet(any(), any(), any(), any(), any(), any())).thenAnswer(inv ->
                List.of(colour(inv.getArgument(2) == null ? "no colour" : "colour=" + inv.getArgument(2), "x")));
        CatalogQueryService service = service(mock(ProductSearch.class));

        FacetView first = service.listFacets(null, null, "a|b", null, null, null, null);
        FacetView second = service.listFacets(null, null, "a", "b|null", null, null, null);
        FacetView none = service.listFacets(null, null, null, null, null, null, null);
        FacetView literal = service.listFacets(null, null, "null", null, null, null, null);

        assertThat(first.productTypes()).extracting(FacetCount::getCode).containsExactly("colour=a|b");
        assertThat(second.productTypes()).extracting(FacetCount::getCode).containsExactly("colour=a");
        assertThat(second.colours()).extracting(FacetCount::getCode).containsExactly("type=b|null");
        assertThat(none.productTypes()).extracting(FacetCount::getCode).containsExactly("no colour");
        assertThat(literal.productTypes()).extracting(FacetCount::getCode).containsExactly("colour=null");
    }

    @Test
    @DisplayName("한도를 넘는 목록 쪽: 빈 목록과 실제 총수, 큰 offset 은 DB 로 내려가지 않는다")
    void hugeListPageIsEmpty() {
        when(products.search(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new PageImpl<>(List.of(Product.of(1L, "dress", 10_000L)), inv.getArgument(7), 45));

        ProductPageView view = service(mock(ProductSearch.class))
                .products(null, null, null, null, null, null, null, null, null, WRAPPING_PAGE, 20);

        assertThat(view.items()).isEmpty();
        assertThat(view.page()).isEqualTo(WRAPPING_PAGE);
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(products).search(any(), any(), any(), any(), any(), any(), any(), pageable.capture());
        assertThat(pageable.getValue().getPageNumber()).isZero();
    }

    @Test
    @DisplayName("끝 위치가 int 에 들어가는 마지막 쪽은 그대로 묻고, 그다음 쪽은 첫 쪽을 묻는다")
    void pageLimitBoundary() {
        int last = Integer.MAX_VALUE / 20 - 1;
        CatalogQueryService service = service(mock(ProductSearch.class));

        service.products(null, null, null, null, null, null, null, null, null, last, 20);
        service.products(null, null, null, null, null, null, null, null, null, last + 1, 20);

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(products, times(2)).search(any(), any(), any(), any(), any(), any(), any(), pageable.capture());
        assertThat(pageable.getAllValues()).extracting(Pageable::getPageNumber).containsExactly(last, 0);
    }

    @Test
    @DisplayName("한도를 넘는 검색 쪽: 관련도순과 정렬 모두 빈 목록과 총수를 답하고 대체 검색 지표가 오르지 않는다")
    void hugeSearchPageIsEmptyWithoutFallback() throws Exception {
        List<LuceneProductSearch.Doc> docs = LongStream.rangeClosed(1, 30)
                .mapToObj(id -> new LuceneProductSearch.Doc(id, "dress " + id, "Dress", "dress"))
                .toList();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (LuceneProductSearch lucene = new LuceneProductSearch(docs)) {
            CatalogQueryService service = service(new FallbackProductSearch(lucene,
                    new com.beomsu.becommerce.catalog.search.LikeProductSearch(products, true), registry));
            when(products.findByProductIdIn(any(), any())).thenAnswer(inv -> {
                Pageable pageable = inv.getArgument(1);
                List<Product> content = pageable.getOffset() < 30
                        ? List.of(Product.of(1L, "dress", 10_000L)) : List.of();
                return new PageImpl<>(content, pageable, 30);
            });

            // 2쪽은 끝을 조금 넘긴 쪽이다. 한도를 넘는 쪽의 답은 이것과 같아야 한다
            for (String sort : new String[]{null, "price_asc"}) {
                ProductPageView slightlyPast = service.products(null, "dress", null, null, null, null, null, null, sort, 2, 20);
                for (int page : new int[]{WRAPPING_PAGE, Integer.MAX_VALUE}) {
                    ProductPageView view = service.products(null, "dress", null, null, null, null, null, null, sort, page, 20);

                    assertThat(view.items()).as("sort=%s page=%d", sort, page).isEmpty();
                    assertThat(view.page()).isEqualTo(page);
                    assertThat(view.totalElements()).isEqualTo(30);
                    assertThat(view.totalPages()).isEqualTo(slightlyPast.totalPages());
                }
            }
        }
        assertThat(registry.get("catalog.search.fallback").counter().count()).isZero();
    }

    @Test
    @DisplayName("한도를 넘는 후보 자르기 쪽: 앞쪽 상품을 돌려주지 않는다")
    void hugeCandidatePageDoesNotWrapToTheFront() {
        ProductSearch like = fixedIds(LongStream.rangeClosed(1, 30).boxed().toList());
        when(stockLevels.quantitiesOf(any())).thenReturn(
                LongStream.rangeClosed(1, 30).boxed().collect(Collectors.toMap(id -> id, id -> 1)));

        ProductPageView view = service(like)
                .products(null, "dress", null, null, null, null, null, true, null, WRAPPING_PAGE, 20);

        assertThat(view.items()).isEmpty();
        assertThat(view.totalElements()).isEqualTo(30);
        assertThat(view.totalPages()).isEqualTo(2);
    }

    @Test
    @DisplayName("처음 읽은 뒤 들어온 색상은 이름표를 다시 읽어 이름으로 보인다")
    void newColourReloadsNames() {
        ProductSearch engine = facetEngine(Map.of("black", 1L), Map.of("black", 1L, "coral", 1L));
        when(products.colourFacet(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(colour("black", "블랙")))
                .thenReturn(List.of(colour("black", "블랙"), colour("coral", "코랄")));
        CatalogQueryService service = service(engine);

        service.facets("dress", null, null, null, null, null, null);
        FacetView view = service.facets("dress", null, null, null, null, null, null);

        assertThat(view.colours()).extracting(FacetCount::getName).containsExactlyInAnyOrder("블랙", "코랄");
    }

    @Test
    @DisplayName("한 색상 코드에 이름이 둘이면 상품이 많은 이름을 쓴다")
    void commonColourNameWins() {
        ProductSearch engine = facetEngine(Map.of("black", 2L));
        when(products.colourFacet(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(colour("black", "블랙"), colour("black", "Black")));   // 개수 내림차순

        FacetView view = service(engine).facets("dress", null, null, null, null, null, null);

        assertThat(view.colours()).extracting(FacetCount::getName).containsExactly("블랙");
    }

    @Test
    @DisplayName("이름 없는 색상 코드 둘이 번갈아 나와도 코드마다 한 번만 다시 읽는다")
    void alternatingNamelessColoursDoNotThrash() {
        Map<String, Long> first = Map.of("mystery", 1L);
        Map<String, Long> second = Map.of("other", 1L);
        ProductSearch engine = facetEngine(first, second, first, second);
        when(products.colourFacet(any(), any(), any(), any(), any(), any())).thenReturn(List.of());
        CatalogQueryService service = service(engine);

        for (int i = 0; i < 4; i++) {
            service.facets("dress", null, null, null, null, null, null);
        }

        verify(products, times(2)).colourFacet(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("이름이 없는 색상 코드는 코드로 보이고, 요청마다 이름표를 다시 읽지 않는다")
    void namelessColourDoesNotReloadEveryTime() {
        Map<String, Long> counts = Map.of("mystery", 1L, "noname", 1L);
        ProductSearch engine = facetEngine(counts, counts, counts);
        when(products.colourFacet(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(colour("black", "블랙"), colour("noname", null)));
        CatalogQueryService service = service(engine);

        for (int i = 0; i < 3; i++) {
            FacetView view = service.facets("dress", null, null, null, null, null, null);
            assertThat(view.colours()).extracting(FacetCount::getName).containsExactlyInAnyOrder("mystery", "noname");
        }

        verify(products, times(1)).colourFacet(any(), any(), any(), any(), any(), any());
    }

    private static ProductSearch fixedIds(List<Long> ids) {
        return new ProductSearch() {
            public SearchPage search(String query, int page, int size) {
                return new SearchPage(ids, ids.size());
            }
            public String engine() { return "test"; }
            public boolean ranksByRelevance() { return false; }
        };
    }

    /** 부를 때마다 다음 색상 개수를 답하는 필터 지원 엔진. */
    @SafeVarargs
    private static ProductSearch facetEngine(Map<String, Long>... colourCounts) {
        ProductSearch engine = mock(ProductSearch.class);
        when(engine.filtersInEngine()).thenReturn(true);
        var stub = when(engine.facets(any(), any(SearchFilters.class)));
        for (Map<String, Long> counts : colourCounts) {
            stub = stub.thenReturn(new SearchFacets(counts, Map.of()));
        }
        return engine;
    }

    private static FacetCount colour(String code, String name) {
        return new CatalogQueryService.SearchFacetCount(code, name, 1);
    }
}
