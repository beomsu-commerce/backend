package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 브랜드 칸(#631). 끄면 지금의 색인과 순서가 그대로이고, 알아본 브랜드를 더하면 그 브랜드의 상품이 올라온다. */
class LuceneBrandTest {

    private static LuceneProductSearch.Doc doc(long id, String name, String brand) {
        return new LuceneProductSearch.Doc(id, name, "Shoes", "light running shoes", "ladieswear", null, "black", 1, true, brand);
    }

    private static final List<LuceneProductSearch.Doc> BRANDED = List.of(
            doc(1, "running shoes", "Other"), doc(2, "running shoes", "Acme"), doc(3, "trail running shoes", "Acme"),
            doc(4, "gold ring", "Jewel"), doc(5, "silver ring", "Jewel"), doc(6, "video doorbell", "Ring"),
            doc(7, "pencil", "Levi's"), doc(8, "Acme shoes", "Unknown"));

    private static final BrandDictionary.Rules ANY = new BrandDictionary.Rules(1, 2, 0.0);

    @Test
    @DisplayName("브랜드를 끄면 브랜드 값이 있어도 색인 크기·결과 순서·개수가 브랜드 없는 카탈로그와 같다")
    void offIsTheSameIndex() throws Exception {
        List<LuceneProductSearch.Doc> plain = BRANDED.stream()
                .map(d -> doc(d.productId(), d.name(), null)).toList();
        try (LuceneProductSearch off = new LuceneProductSearch(BRANDED);
             LuceneProductSearch none = new LuceneProductSearch(plain)) {
            for (String q : List.of("acme running shoes", "ring", "jewel", "shoes", "levis")) {
                assertThat(off.search(q, 0, 10)).as(q).isEqualTo(none.search(q, 0, 10));
            }
            assertThat(off.search("jewel", 0, 10).ids()).isEmpty();
            assertThat(off.ramBytes()).isEqualTo(none.ramBytes());
        }
    }

    @Test
    @DisplayName("브랜드 칸이 있어도 더하는 절이 없으면 순서가 같고, 알아본 브랜드를 더하면 그 상품이 앞선다")
    void brandClauseRaisesTheBrand() throws Exception {
        List<LuceneProductSearch.Doc> shoes = BRANDED.subList(0, 3);            // 이름이 같고 브랜드만 다른 신발
        try (LuceneProductSearch off = new LuceneProductSearch(shoes);
             LuceneProductSearch on = new LuceneProductSearch(shoes, true)) {
            assertThat(on.search("acme running shoes", List.of(), 0, 10)).isEqualTo(off.search("acme running shoes", 0, 10));
            assertThat(off.search("acme running shoes", 0, 10).ids()).first().isEqualTo(1L);
            var acme = List.of(new EngineQuery.BrandClause("acme", true, 2.0f));
            assertThat(on.search("acme running shoes", acme, 0, 10).ids().subList(0, 2)).containsExactly(2L, 3L);
        }
    }

    @Test
    @DisplayName("알아본 브랜드는 모든 단어가 맞아야 하고, 검색어 전체를 맞출 때는 한 단어면 된다")
    void allTermsOrAny() throws Exception {
        List<LuceneProductSearch.Doc> docs = List.of(doc(1, "a", "North Face"), doc(2, "b", "North Star"));
        try (LuceneProductSearch on = new LuceneProductSearch(docs, true)) {
            var all = List.of(new EngineQuery.BrandClause("north face", true, 5.0f));
            var any = List.of(new EngineQuery.BrandClause("north face", false, 5.0f));
            assertThat(on.search("pencil", all, 0, 10).ids()).containsExactly(1L);
            assertThat(on.search("pencil", any, 0, 10).ids()).containsExactly(1L, 2L);
        }
    }

    @Test
    @DisplayName("검색어에서 가장 긴 브랜드를 찾고, 아포스트로피는 무시하고, Unknown 은 브랜드가 아니다")
    void detect() {
        BrandDictionary brands = BrandDictionary.of(List.of(
                doc(1, "a", "North Face"), doc(2, "b", "North"), doc(3, "c", "Levi's"), doc(4, "d", "Unknown")));
        assertThat(brands.detect("The NORTH face jacket", ANY)).containsExactly("north face");
        assertThat(brands.detect("levis 501", ANY)).containsExactly("levis");
        assertThat(brands.detect("unknown jacket", ANY)).isEmpty();
        assertThat(brands.detect("northern lights", ANY)).isEmpty();
    }

    @Test
    @DisplayName("상품명에 흔한 일반어 브랜드는 그 브랜드 상품의 비율로 거르고, 상품 수와 글자 수 하한도 지킨다")
    void genericWordsAreFiltered() {
        BrandDictionary brands = BrandDictionary.of(BRANDED);
        assertThat(brands.detect("ring", ANY)).containsExactly("ring");
        assertThat(brands.detect("ring", new BrandDictionary.Rules(1, 2, 0.5))).isEmpty();
        // Acme 는 상품명에 한 번 나오지만 그 상품의 브랜드가 아니다
        assertThat(brands.detect("acme", new BrandDictionary.Rules(1, 2, 0.5))).isEmpty();
        assertThat(brands.detect("jewel", new BrandDictionary.Rules(2, 2, 0.9))).containsExactly("jewel");
        assertThat(brands.detect("jewel", new BrandDictionary.Rules(3, 2, 0.0))).isEmpty();
        assertThat(brands.detect("ring", new BrandDictionary.Rules(1, 5, 0.0))).isEmpty();
    }
}
