package com.beomsu.becommerce.catalog.internal;

import com.beomsu.becommerce.inventory.StockLevels;
import com.beomsu.becommerce.catalog.CatalogException;
import com.beomsu.becommerce.catalog.search.CandidateFiltering;
import com.beomsu.becommerce.catalog.search.LikeProductSearch;
import com.beomsu.becommerce.catalog.search.ProductSearch;
import com.beomsu.becommerce.catalog.search.QueryRewriter;
import com.beomsu.becommerce.catalog.search.SearchFacets;
import com.beomsu.becommerce.catalog.search.SearchFilters;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 카탈로그 조회 애플리케이션 서비스 — 쇼핑몰 화면의 읽기 진입점.
 *
 * <p>쓰기 표면이 없다. 상품은 마이그레이션의 시드와 앱 밖의 적재로 채워지고, 가격·재고의 권위는 여전히
 * 주문 생성({@code CheckoutService})이 쥔다. 여기서는 탐색에 필요한 것만 읽어 뷰로 넘긴다.
 *
 * <p>읽기 전용 트랜잭션이라 지연 로딩으로 커넥션을 오래 잡지 않는다. 목록에서 카테고리 이름과
 * 재고를 붙일 때는 페이지에 실린 상품 id로 <b>한 번에</b> 읽어 N+1을 피한다.
 */
@Service
@Transactional(readOnly = true)
public class CatalogQueryService {

    /** 한 번에 요청할 수 있는 최대 페이지 크기 — 큰 size로 전건을 훑는 요청을 막는다. */
    private static final int MAX_PAGE_SIZE = 60;

    /** 상세 응답에 싣는 리뷰 수 상한 — 응답이 무한히 커지지 않게 한다(#168). */
    private static final int REVIEW_LIMIT = 20;

    /** 관련도 엔진 결과를 사용자 정렬로 다시 자를 때 쓰는 후보 수(#236). */
    private static final int SORT_CANDIDATES = 500;

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final StockLevels stockLevels;
    private final ProductReviewRepository reviewRepository;
    private final FacetCache facetCache;
    private final ProductSearch productSearch;
    private final CandidateFiltering candidateFiltering;
    private final com.beomsu.becommerce.catalog.search.QueryRewriting rewriting;

    private QueryRewriter.Rewritten rewrite(String q) {
        return rewriting == null ? new QueryRewriter.Rewritten(q, null, List.of(), false) : rewriting.rewrite(q);
    }
    private volatile Map<String, String> colourNames;

    public CatalogQueryService(ProductRepository productRepository,
                               CategoryRepository categoryRepository,
                               StockLevels stockLevels,
                               ProductReviewRepository reviewRepository,
                               FacetCache facetCache,
                               ProductSearch productSearch) {
        this(productRepository, categoryRepository, stockLevels, reviewRepository, facetCache, productSearch, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CatalogQueryService(ProductRepository productRepository,
                               CategoryRepository categoryRepository,
                               StockLevels stockLevels,
                               ProductReviewRepository reviewRepository,
                               FacetCache facetCache,
                               ProductSearch productSearch,
                               com.beomsu.becommerce.catalog.search.QueryRewriting rewriting) {
        this.rewriting = rewriting;
        this.productRepository = productRepository;
        this.categoryRepository = categoryRepository;
        this.stockLevels = stockLevels;
        this.reviewRepository = reviewRepository;
        this.facetCache = facetCache;
        this.productSearch = productSearch;
        this.candidateFiltering = new CandidateFiltering(productRepository, stockLevels);
    }

    /**
     * 대분류 코드 → 이름, 노출 순서대로(#284). <b>상품 수를 세지 않는다.</b> 홈 2쪽이 행 제목을 붙일 때 요청마다 부르는데,
     * {@link #categories()} 로 받으면 대분류마다 count 가 돌아(5개 합 약 19ms) 2쪽 용량을 깎았다.
     */
    public java.util.Map<String, String> topCategoryNames() {
        java.util.Map<String, String> names = new java.util.LinkedHashMap<>();
        categoryRepository.findByParentCodeIsNullOrderBySortOrderAsc().forEach(c -> names.put(c.getCode(), c.getName()));
        return names;
    }

    /**
     * 대분류 목록 — 노출 순서대로, 상품 수를 함께 센다.
     *
     * <p>대분류의 상품 수는 {@code category_code}로 한 번에 세도 **중분류 합과 같다** — 중분류가
     * 대분류를 빠짐없이 나누기 때문이다(모든 상품에 중분류가 있다). 그래서 자식을 더하지 않는다.
     */
    public List<CategoryView> categories() {
        return categoryRepository.findByParentCodeIsNullOrderBySortOrderAsc().stream()
                .map(this::view)
                .toList();
    }

    /**
     * 카테고리 트리 — 대분류와 그 중분류를 **부모 다음에 자식들** 순서로 편다.
     *
     * <p>화면이 한 번의 요청으로 사이드바를 그리게 하려는 것이다. 전체가 77행(대분류 5 + 중분류 72)이라
     * 평평하게 내려도 작다. 정렬은 대분류가 전체 순서, 중분류가 같은 부모 안에서의 순서다.
     */
    public List<CategoryView> categoryTree() {
        List<Category> all = categoryRepository.findAllByOrderBySortOrderAsc();
        Map<String, List<Category>> childrenOf = all.stream()
                .filter(c -> c.getParentCode() != null)
                .collect(Collectors.groupingBy(Category::getParentCode, LinkedHashMap::new, Collectors.toList()));
        List<CategoryView> flat = new ArrayList<>();
        for (Category parent : all) {
            if (parent.getParentCode() != null) {
                continue;
            }
            flat.add(view(parent));
            childrenOf.getOrDefault(parent.getCode(), List.of()).forEach(child -> flat.add(view(child)));
        }
        return flat;
    }

    /** 대분류면 자기 상품 수(중분류 합), 중분류면 자기 상품 수. */
    private CategoryView view(Category category) {
        long count = category.getParentCode() == null
                ? productRepository.countByCategoryCode(category.getCode())
                : productRepository.countBySubcategoryCode(category.getCode());
        return CategoryView.of(category, count);
    }

    /** 이 코드가 중분류인가. 대분류거나 모르는 코드면 false → 대분류 필터로 떨어진다. */
    private boolean isSubcategory(String code) {
        return categoryRepository.findById(code).map(c -> c.getParentCode() != null).orElse(false);
    }

    /**
     * 상품 목록 — 검색어·카테고리·추천·색상·종류·가격 범위로 좁히고 정렬·페이지네이션을 적용한다.
     * 검색어가 있으면 검색 경로를 타고 추천을 뺀 나머지 필터를 함께 건다(검색 화면이 쓰는 경로다).
     *
     * <p>검색어가 없으면 필터는 하나의 질의로 내려간다(리포지토리 {@link ProductRepository#search}). null인
     * 필터는 조건에서 빠지므로 조합마다 메서드를 만들지 않는다.
     *
     * <p>{@code category}는 **대분류와 중분류를 모두 받는다**. 파라미터를 둘로 나누면
     * {@code ?category=ladieswear&subcategory=menswear.knitwear} 같은 모순된 조합이 만들어지고
     * 그걸 검증할 에러 케이스가 늘어난다. 코드 하나로 해석하는 편이 상태가 하나다.
     * 대분류 코드는 {@code categoryCode}로, 중분류 코드는 {@code subcategoryCode}로 내려간다.
     */
    public ProductPageView products(String category, String q, Boolean featured,
                                    String colour, String productType,
                                    Long minPrice, Long maxPrice, String sort, int page, int size) {
        return products(category, q, featured, colour, productType, minPrice, maxPrice, null, sort, page, size);
    }

    /**
     * {@code inStock} 이 true 면 재고 있는 상품만. 검색어가 있으면 <b>필터와 함께</b> 건다(#244) — 전에는 검색어가
     * 다른 필터를 모두 무시했다. 추천(featured)은 검색 필터가 아니다.
     *
     * <p>끝 위치 {@code (page + 1) * size} 가 {@code int} 를 넘는 쪽은 DB 와 검색 엔진이 받지 못한다(#612). 첫 쪽의
     * 총수에 빈 목록을 붙여 답한다. 끝을 조금 넘긴 쪽이 주는 답과 같다.
     */
    public ProductPageView products(String category, String q, Boolean featured,
                                    String colour, String productType,
                                    Long minPrice, Long maxPrice, Boolean inStock, String sort, int page, int size) {
        int pageNumber = Math.max(page, 0);
        int pageSize = clampSize(size);
        if ((pageNumber + 1L) * pageSize > Integer.MAX_VALUE) {
            ProductPageView first = productsWithinRange(category, q, featured, colour, productType,
                    minPrice, maxPrice, inStock, sort, 0, pageSize);
            return ProductPageView.of(List.of(), pageNumber, pageSize, first.totalElements(), first.totalPages());
        }
        return productsWithinRange(category, q, featured, colour, productType,
                minPrice, maxPrice, inStock, sort, pageNumber, pageSize);
    }

    private ProductPageView productsWithinRange(String category, String q, Boolean featured,
                                                String colour, String productType, Long minPrice, Long maxPrice,
                                                Boolean inStock, String sort, int page, int size) {
        if (q != null && !q.isBlank()) {
            // 한국어·미국식 검색어를 카탈로그의 말로 고친다(#260). 한국어 색상은 색상 필터가 된다
            QueryRewriter.Rewritten r = rewrite(q.trim());
            String effectiveColour = colour == null || colour.isBlank() ? r.colourCode() : colour;
            if (!r.text().isBlank()) {
                return search(r.text(), searchFilters(category, effectiveColour, productType, minPrice, maxPrice, inStock),
                        sort, page, size);
            }
            if (r.colourCode() != null) {
                colour = effectiveColour;                    // 검색어가 전부 필터로 바뀌었다 → 목록으로
                q = null;
            } else {
                return search(q.trim(), searchFilters(category, colour, productType, minPrice, maxPrice, inStock),
                        sort, page, size);
            }
        }
        String[] axis = categoryAxis(category);
        Page<Product> result = Boolean.TRUE.equals(inStock)
                ? productRepository.searchInStock(axis[0], axis[1], blankToNull(colour), blankToNull(productType),
                        minPrice, maxPrice, featured, PageRequest.of(page, size, columnSortOf(sort)))
                : productRepository.search(axis[0], axis[1], blankToNull(colour), blankToNull(productType),
                        minPrice, maxPrice, featured, PageRequest.of(page, size, sortOf(sort)));
        return toPageView(result);
    }

    /**
     * 검색어 경로(#236, ADR-051). 어느 구현이 답하든 <b>id 와 순서만</b> 받고 상품·재고는 DB 에서 채운다.
     *
     * <ul>
     *   <li>정렬을 고르지 않았으면({@code null}·{@code relevance}) 검색 구현의 순서를 그대로 쓴다.
     *       관련도 엔진이면 관련도순, LIKE 면 신상품순이다</li>
     *   <li>정렬을 골랐으면 LIKE 는 일치하는 전체 안에서 정렬하고(지금까지의 동작), 관련도 엔진은 상위
     *       {@value #SORT_CANDIDATES}개 후보 안에서 정렬한다 — "검색 결과 안에서 가격순"이다</li>
     * </ul>
     */
    private ProductPageView search(String keyword, SearchFilters filters, String sort, int page, int size) {
        if (sort == null || sort.isBlank() || "relevance".equals(sort)) {
            ProductSearch.SearchPage hits;
            if (productSearch.filtersInEngine()) {
                hits = productSearch.searchFiltered(keyword, filters, page, size);
            } else if (filters.isEmpty()) {
                hits = productSearch.search(keyword, page, size);
            } else {
                hits = candidateFiltering.filter(productSearch, keyword, filters, page, size);
            }
            return toPageView(hydrate(hits, PageRequest.of(page, size)));
        }
        Pageable pageable = PageRequest.of(page, size, sortOf(sort));
        if (productSearch instanceof LikeProductSearch like && filters.isEmpty()) {
            return toPageView(like.searchSorted(keyword, pageable));
        }
        List<Long> candidates = productSearch.filtersInEngine()
                ? productSearch.searchFiltered(keyword, filters, 0, SORT_CANDIDATES).ids()
                : candidateFiltering.filter(productSearch, keyword, filters, 0, SORT_CANDIDATES).ids();
        if (candidates.isEmpty()) {
            return toPageView(Page.empty(pageable));
        }
        return toPageView(productRepository.findByProductIdIn(candidates, pageable));
    }

    /** 목록 필터 인자를 검색 필터로 옮긴다. 카테고리는 대분류·중분류를 가린다. */
    private SearchFilters searchFilters(String category, String colour, String productType,
                                        Long minPrice, Long maxPrice, Boolean inStock) {
        String[] axis = categoryAxis(category);
        return new SearchFilters(axis[0], axis[1], blankToNull(colour), blankToNull(productType),
                minPrice, maxPrice, Boolean.TRUE.equals(inStock));
    }

    /**
     * 검색어가 있는 패싯(#244). 엔진이 필터를 처리하면 엔진이 일치 집합 전체를 세고, 아니면 상위 후보 안에서 센다.
     * 색상 이름은 DB 의 코드→이름 표로 붙인다.
     */
    public FacetView facets(String q, String category, String colour, String productType,
                            Long minPrice, Long maxPrice, Boolean inStock) {
        if (q == null || q.isBlank()) {
            return listFacets(category, null, colour, productType, minPrice, maxPrice, inStock);
        }
        QueryRewriter.Rewritten r = rewrite(q.trim());
        String effectiveColour = colour == null || colour.isBlank() ? r.colourCode() : colour;
        if (r.text().isBlank() && r.colourCode() != null) {
            return listFacets(category, null, effectiveColour, productType, minPrice, maxPrice, inStock);
        }
        String text = r.text().isBlank() ? q.trim() : r.text();
        SearchFilters filters = searchFilters(category, effectiveColour, productType, minPrice, maxPrice, inStock);
        SearchFacets counts = productSearch.filtersInEngine()
                ? productSearch.facets(text, filters)
                : candidateFiltering.facets(productSearch, text, filters);
        Map<String, String> names = colourNames(counts.colours().keySet());
        return new FacetView(facetList(counts.colours(), names), facetList(counts.productTypes(), Map.of()));
    }

    private static List<FacetCount> facetList(Map<String, Long> counts, Map<String, String> names) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> (FacetCount) new SearchFacetCount(e.getKey(), names.getOrDefault(e.getKey(), e.getKey()), e.getValue()))
                .toList();
    }

    /**
     * 색상 코드 → 이름. 20종이라 읽어 두고, 모르는 코드가 나올 때만 다시 읽는다(#612).
     * 다시 읽어도 이름이 없는 코드는 코드를 이름으로 담아 둔다. 그래야 요청마다 다시 읽지 않는다.
     * 그 코드에 나중에 이름이 생기면, 다른 모르는 코드가 나오거나 다시 띄울 때 바뀐다.
     */
    private Map<String, String> colourNames(Set<String> codes) {
        Map<String, String> cached = colourNames;
        if (cached != null && cached.keySet().containsAll(codes)) {
            return cached;
        }
        // 앞서 담아 둔 것을 버리지 않는다. 버리면 이름 없는 코드 둘이 번갈아 나올 때마다 다시 읽는다
        Map<String, String> names = cached == null ? new HashMap<>() : new HashMap<>(cached);
        // 개수 내림차순이라, 한 코드에 이름이 둘이면 먼저 나온 쪽이 상품이 많은 이름이다
        names.putAll(productRepository.colourFacet(null, null, null, null, null, null).stream()
                .filter(f -> f.getName() != null)
                .collect(Collectors.toMap(FacetCount::getCode, FacetCount::getName, (common, rarer) -> common)));
        codes.forEach(code -> names.putIfAbsent(code, code));
        colourNames = Map.copyOf(names);
        return names;
    }

    /**
     * 검색 패싯의 한 값. 컴포넌트 이름을 {@code getCode} 로 지으면 JSON 키도 {@code getCode} 가 되어 DB 패싯
     * ({@code code})과 응답 모양이 갈린다 — 실측 하네스가 잡았다(#244). 그래서 이름은 {@code code} 로 두고 게터를 따로 단다.
     */
    record SearchFacetCount(String code, String name, long count) implements FacetCount {

        @Override
        public String getCode() {
            return code;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public long getCount() {
            return count;
        }
    }


    /** 검색 결과 순서를 지키며 상품을 채운다. 색인에는 있는데 DB 에 없는 id(삭제된 상품)는 뺀다. */
    private Page<Product> hydrate(ProductSearch.SearchPage hits, Pageable pageable) {
        Map<Long, Product> byId = productRepository.findAllById(hits.ids()).stream()
                .collect(Collectors.toMap(Product::getProductId, p -> p));
        List<Product> ordered = hits.ids().stream().map(byId::get).filter(Objects::nonNull).toList();
        return new PageImpl<>(ordered, pageable, hits.total());
    }

    /**
     * 패싯 — 필터 패널이 쓸 색상·상품 종류의 값과 개수.
     *
     * <p>각 패싯은 <b>자기 축을 뺀</b> 나머지 필터만 적용한다(색상 패싯은 색상 필터 없이, 종류 패싯은
     * 종류 필터 없이). 그래야 한 값을 고른 상태에서도 다른 값의 개수가 그대로 보인다. 검색어가 있는 패싯은
     * {@link #facets(String, String, String, String, Long, Long, Boolean)} 가 센다.
     */
    public FacetView facets(String category, Boolean featured, String colour, String productType,
                            Long minPrice, Long maxPrice) {
        return listFacets(category, featured, colour, productType, minPrice, maxPrice, null);
    }

    /**
     * 검색어 없는 패싯. {@code inStock} 이 true 면 품절을 빼고 센다(#612).
     *
     * <p>이 결과도 {@link FacetCache} 를 거친다. 재고가 바뀌어도 비우지 않으므로 TTL(기본 60초) 동안 낡을 수 있다.
     * 캐시를 건너뛰면 품절 조건이 붙은 집계 두 번이 요청마다 돈다.
     */
    public FacetView listFacets(String category, Boolean featured, String colour, String productType,
                                Long minPrice, Long maxPrice, Boolean inStock) {
        boolean inStockOnly = Boolean.TRUE.equals(inStock);
        String[] axis = categoryAxis(category);
        // **요청마다 세지 않는다**(ADR-044). 패싯은 카탈로그가 바뀔 때만 달라지는데, 실측에서
        // 패싯이 페이지 지연의 82~90% 를 차지했다. 키는 필터 조합이다 — 값이 아니라 **조합**이 키다.
        FacetCache.Key key = new FacetCache.Key(axis[0], axis[1], blankToNull(colour), blankToNull(productType),
                minPrice, maxPrice, featured, inStockOnly);
        return facetCache.get(key, () -> {
            List<FacetCount> colours = inStockOnly
                    ? productRepository.colourFacetInStock(axis[0], axis[1],
                            blankToNull(productType), minPrice, maxPrice, featured)
                    : productRepository.colourFacet(axis[0], axis[1],
                            blankToNull(productType), minPrice, maxPrice, featured);
            List<FacetCount> productTypes = inStockOnly
                    ? productRepository.typeFacetInStock(axis[0], axis[1],
                            blankToNull(colour), minPrice, maxPrice, featured)
                    : productRepository.typeFacet(axis[0], axis[1],
                            blankToNull(colour), minPrice, maxPrice, featured);
            return new FacetView(colours, productTypes);
        });
    }

    /**
     * 카테고리 코드를 {@code [categoryCode, subcategoryCode]} 한 쌍으로 푼다.
     * 대분류면 앞자리만, 중분류면 뒷자리만 채운다(둘 다 채우면 대분류 필터가 중분류를 덮어쓴다).
     */
    private String[] categoryAxis(String category) {
        if (category == null || category.isBlank()) {
            return new String[]{null, null};
        }
        return isSubcategory(category) ? new String[]{null, category} : new String[]{category, null};
    }

    /** 빈 문자열 필터는 "없음"으로 본다 — 폼이 빈 값을 보내는 경우를 조건에서 빼기 위해서다. */
    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    /** 상품 상세. 없는 상품은 주문 경로와 같은 코드(PRODUCT_NOT_FOUND)로 404를 낸다. */
    public ProductDetailView product(long productId) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> CatalogException.productNotFound(productId));
        return ProductDetailView.of(product, categoryNames().get(product.getCategoryCode()),
                inStock(product.getProductId()), reviewsOf(product.getProductId()));
    }

    /**
     * 리뷰 목록 — <b>합성임을 값으로 표시한다</b>(#168).
     *
     * <p>개수를 세어 평균을 내지 않는다. 화면은 "리뷰 4.3점"을 말하지 않고, 리뷰는 <b>읽는 것</b>으로만
     * 남는다(ADR-046). 최신순 상한을 두는 이유는 상세 응답이 무한히 커지지 않게 하기 위함이다.
     */
    private List<ProductDetailView.ReviewView> reviewsOf(long productId) {
        return reviewRepository.findByProductIdOrderByIdDesc(productId, PageRequest.of(0, REVIEW_LIMIT))
                .stream()
                .map(r -> new ProductDetailView.ReviewView(r.getSource(), r.getRating(), r.getBody(),
                        r.getAuthorLabel(), r.getCreatedAt().toString()))
                .toList();
    }

    private ProductPageView toPageView(Page<Product> page) {
        Map<String, String> names = categoryNames();
        Map<Long, Integer> stockByProduct = stockByProduct(page.getContent());
        List<ProductSummaryView> items = page.getContent().stream()
                .map(p -> ProductSummaryView.of(p, names.get(p.getCategoryCode()),
                        stockByProduct.getOrDefault(p.getProductId(), 0) > 0))
                .toList();
        return ProductPageView.of(items, page.getNumber(), page.getSize(),
                page.getTotalElements(), page.getTotalPages());
    }

    private Map<String, String> categoryNames() {
        return categoryRepository.findAll().stream()
                .collect(Collectors.toMap(Category::getCode, Category::getName));
    }

    /** 페이지에 실린 상품들의 재고를 한 번에 읽는다. 행이 없는 상품은 맵에 없고 품절로 본다. */
    private Map<Long, Integer> stockByProduct(List<Product> products) {
        List<Long> ids = products.stream().map(Product::getProductId).toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return stockLevels.quantitiesOf(ids);
    }

    private boolean inStock(long productId) {
        return stockLevels.quantityOf(productId).map(quantity -> quantity > 0).orElse(false);
    }

    /**
     * 여러 상품의 <b>재고 보유 여부</b>만 한 번에 돌려준다(N+1 방지).
     *
     * <p>재고 행이 있고 수량이 0 보다 커야 보유다(#623). {@link #inStock(long)} 과 같은
     * 규칙이다. 위시리스트처럼 상품 id 묶음에서 카드 값을 만들어야 하는 다른 모듈이 쓴다.
     */
    public Set<Long> idsInStock(Collection<Long> productIds) {
        if (productIds.isEmpty()) {
            return Set.of();
        }
        Map<Long, Integer> quantities = stockLevels.quantitiesOf(productIds);
        return productIds.stream()
                .filter(id -> quantities.getOrDefault(id, 0) > 0)
                .collect(Collectors.toSet());
    }

    /**
     * <b>지금 품절(quantity = 0) 인 상품 id</b> — 홈의 {@code PRE} 재고 확인(#317)이 모델 호출 전에 쓴다.
     *
     * <p>id 묶음이 아니라 <b>조건 질의</b>라서 상한(limit)이 필요하다. 품절이 많아지면 이 목록이 커지고
     * 요청마다 그만큼 더 읽는다 — 품절이 적다는 가정 위에 선 방식이라 상한을 둔다.
     *
     * <p>재고 행이 없는 상품은 담지 않는다. 담으려면 요청마다 상품 표 전체를 재고 표와 맞춰 봐야 한다.
     * {@code PRE} 로 만든 행에 그런 상품이 섞이면 카드가 {@code inStock=false} 로 나간다.
     */
    public Set<Long> soldOutProductIds(int limit) {
        if (limit <= 0) {
            return Set.of();
        }
        return Set.copyOf(stockLevels.soldOutIds(limit));
    }

    private static int clampSize(int size) {
        return Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    }

    /** 같은 정렬을 {@code products} 표의 컬럼 이름으로. 네이티브 SQL 은 속성 이름을 컬럼으로 바꿔 주지 않는다. */
    private static Sort columnSortOf(String sort) {
        return Sort.by(sortOf(sort).stream()
                .map(order -> order.withProperty(switch (order.getProperty()) {
                    case "createdAt" -> "created_at";
                    case "productId" -> "product_id";
                    default -> order.getProperty();
                }))
                .toList());
    }

    /** 정렬 키를 Sort로 옮긴다. 알 수 없는 키는 신상품순으로 떨어뜨린다(500을 내지 않는다). */
    private static Sort sortOf(String sort) {
        return switch (sort == null ? "newest" : sort) {
            case "price_asc" -> Sort.by(Sort.Order.asc("price"), Sort.Order.asc("productId"));
            case "price_desc" -> Sort.by(Sort.Order.desc("price"), Sort.Order.asc("productId"));
            case "name" -> Sort.by(Sort.Order.asc("name"), Sort.Order.asc("productId"));
            default -> Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("productId"));
        };
    }
}
