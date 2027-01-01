package com.beomsu.becommerce;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
    @DisplayName("검색 안내 문구는 브랜드를 말하지 않는다")
    void guideTextsDoNotPromiseBrandSearch() throws IOException {
        assertThat(read("search.html")).doesNotContain("상품명이나 브랜드");
        assertThat(read("assets/store.js")).doesNotContain("상품·브랜드 검색");
    }
}
