package com.beomsu.becommerce;

import com.beomsu.becommerce.catalog.internal.CatalogQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 검색 화면이 정렬을 고르지 않은 검색을 서버의 관련도순에 맡기는지, 안내 문구가 기본 검색이 보는 것만 말하는지 본다(#614).
 * 브라우저 없이 정적 파일의 글을 읽는다.
 */
@DisplayName("스토어 검색 화면")
class StorefrontSearchScreenTest {

    /** 정렬한 검색이 후보를 자르는 수. 서버 상수가 바뀌면 화면의 숫자와 문구도 같이 바꾸게 여기서 읽는다. */
    private static final Object SORT_CANDIDATES =
            ReflectionTestUtils.getField(CatalogQueryService.class, "SORT_CANDIDATES");

    private static String read(String name) throws IOException {
        return Files.readString(RepoRoot.resolve("commerce/src/main/resources/static/" + name), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("정렬의 첫 선택지는 값이 없는 관련도순이다")
    void relevanceIsTheDefaultOption() throws IOException {
        assertThat(read("search.html"))
                .containsPattern("<select [^>]*id=\"sort\"[^>]*>\\s*<option value=\"\">관련도순</option>");
    }

    @Test
    @DisplayName("고르지 않았거나 모르는 정렬은 보내지 않는다")
    void sortIsSentOnlyWhenChosen() throws IOException {
        assertThat(read("search.html"))
                .contains("var SORTS = ['newest', 'price_asc', 'price_desc', 'name'];")
                .contains("var sort = SORTS.indexOf(Store.qs('sort')) < 0 ? '' : Store.qs('sort');")
                .contains("(sort ? '&sort=' + sort : '')")
                .doesNotContain("Store.qs('sort') || 'newest'");
    }

    @Test
    @DisplayName("정렬을 고른 검색의 총수가 후보 수와 같을 때만 상위 후보 안에서 정렬했다고 알린다")
    void sortedSearchSaysItSortedWithinCandidates() throws IOException {
        assertThat(read("search.html"))
                .contains("<p class=\"muted\" id=\"sort-note\" style=\"font-size:13px\" hidden>검색어와 가장 잘 맞는 상품 "
                        + SORT_CANDIDATES + "개 안에서 정렬했습니다.</p>")
                .contains("var SORT_CANDIDATES = " + SORT_CANDIDATES + ";")
                .contains("document.getElementById('sort-note').hidden = !(sort && d.totalElements === SORT_CANDIDATES);");
    }

    @Test
    @DisplayName("검색 안내 문구는 브랜드를 말하지 않는다")
    void guideTextsDoNotPromiseBrandSearch() throws IOException {
        assertThat(read("search.html")).doesNotContain("상품명이나 브랜드");
        assertThat(read("assets/store.js")).doesNotContain("상품·브랜드 검색");
    }
}
