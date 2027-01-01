package com.beomsu.becommerce.catalog.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 사람 판정 평가의 브랜드 구성(#631)이 뜻한 질의를 돌리는지 본다. 앱은 브랜드를 색인하지 않는다(ADR-101). */
class BrandRankHarnessTest {

    private static LuceneProductSearch.Doc doc(long id, String name) {
        return new LuceneProductSearch.Doc(id, name, "Shoes", "light running shoes");
    }

    private static final List<BrandDictionary.Item> ITEMS = List.of(
            new BrandDictionary.Item("running shoes", "Other"), new BrandDictionary.Item("running shoes", "Acme"),
            new BrandDictionary.Item("gold ring", "Jewel"), new BrandDictionary.Item("silver ring", "Jewel"),
            new BrandDictionary.Item("video doorbell", "Ring"), new BrandDictionary.Item("pencil", "Levi's"),
            new BrandDictionary.Item("Acme shoes", "Unknown"), new BrandDictionary.Item("a", "North Face"),
            new BrandDictionary.Item("b", "North"));

    private static final BrandDictionary.Rules ANY = new BrandDictionary.Rules(1, 2, 0.0);

    @Test
    @DisplayName("브랜드 칸을 더해도 더하는 절이 없으면 순서가 앱과 같고, 알아본 브랜드를 더하면 그 상품이 앞선다")
    void brandClauseRaisesTheBrand() throws Exception {
        List<LuceneProductSearch.Doc> docs = List.of(doc(1, "running shoes"), doc(2, "running shoes"), doc(3, "trail running shoes"));
        Map<Long, String> brands = Map.of(1L, "Other", 2L, "Acme", 3L, "Acme");
        try (LuceneProductSearch app = new LuceneProductSearch(docs);
             LuceneProductSearch with = BrandRankHarness.index(docs, brands)) {
            assertThat(BrandRankHarness.search(with, "acme running shoes", List.of()))
                    .isEqualTo(app.search("acme running shoes", 0, 10).ids()).first().isEqualTo(1L);
            var acme = List.of(new BrandRankHarness.BrandClause("acme", true, 2.0f));
            assertThat(BrandRankHarness.search(with, "acme running shoes", acme).subList(0, 2)).containsExactly(2L, 3L);
        }
    }

    @Test
    @DisplayName("알아본 브랜드는 모든 단어가 맞아야 하고, 검색어 전체를 맞출 때는 한 단어면 된다")
    void allTermsOrAny() throws Exception {
        List<LuceneProductSearch.Doc> docs = List.of(doc(1, "a"), doc(2, "b"));
        try (LuceneProductSearch with = BrandRankHarness.index(docs, Map.of(1L, "North Face", 2L, "North Star"))) {
            var all = List.of(new BrandRankHarness.BrandClause("north face", true, 5.0f));
            var any = List.of(new BrandRankHarness.BrandClause("north face", false, 5.0f));
            assertThat(BrandRankHarness.search(with, "pencil", all)).containsExactly(1L);
            assertThat(BrandRankHarness.search(with, "pencil", any)).containsExactly(1L, 2L);
        }
    }

    @Test
    @DisplayName("검색어에서 가장 긴 브랜드를 찾고, 아포스트로피는 무시하고, Unknown 은 브랜드가 아니다")
    void detect() {
        BrandDictionary brands = BrandDictionary.of(ITEMS);
        assertThat(brands.detect("The NORTH face jacket", ANY)).containsExactly("north face");
        assertThat(brands.detect("levis 501", ANY)).containsExactly("levis");
        assertThat(brands.detect("unknown jacket", ANY)).isEmpty();
        assertThat(brands.detect("northern lights", ANY)).isEmpty();
    }

    @Test
    @DisplayName("상품명에 흔한 일반어 브랜드는 그 브랜드 상품의 비율로 거르고, 상품 수와 글자 수 하한도 지킨다")
    void genericWordsAreFiltered() {
        BrandDictionary brands = BrandDictionary.of(ITEMS);
        assertThat(brands.detect("ring", ANY)).containsExactly("ring");
        assertThat(brands.detect("ring", new BrandDictionary.Rules(1, 2, 0.5))).isEmpty();
        // Acme 는 상품명에 한 번 나오지만 그 상품의 브랜드가 아니다
        assertThat(brands.detect("acme", new BrandDictionary.Rules(1, 2, 0.5))).isEmpty();
        assertThat(brands.detect("jewel", new BrandDictionary.Rules(2, 2, 0.9))).containsExactly("jewel");
        assertThat(brands.detect("jewel", new BrandDictionary.Rules(3, 2, 0.0))).isEmpty();
        assertThat(brands.detect("ring", new BrandDictionary.Rules(1, 5, 0.0))).isEmpty();
    }
}
