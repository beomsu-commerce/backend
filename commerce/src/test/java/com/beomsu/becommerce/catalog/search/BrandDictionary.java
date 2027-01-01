package com.beomsu.becommerce.catalog.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 검색어에 브랜드가 들었는지 알아본다(#631). 사람 판정 평가에서 기준을 넘지 못해 앱에는 넣지 않았다(ADR-101).
 * 쓰는 것은 검색어 글자와 색인 대상 상품의 브랜드·상품명뿐이다.
 *
 * <p>{@code ring} · {@code tops} 같은 일반어도 브랜드 이름일 수 있다. 상품명에 그 말이 든 상품 가운데 그 브랜드의 상품이
 * 차지하는 비율이 낮으면 일반어로 보고 거른다.
 */
final class BrandDictionary {

    /**
     * 브랜드로 치는 기준.
     *
     * @param minProducts   그 브랜드의 상품 수 하한
     * @param minLength     브랜드 이름(다듬은 것)의 글자 수 하한
     * @param minTitleShare 상품명에 그 말이 든 상품 가운데 그 브랜드 상품의 비율 하한. 상품명에 한 번도 안 나오면 1 로 본다
     */
    record Rules(int minProducts, int minLength, double minTitleShare) {
    }

    /** 상품 한 행에서 알아보기에 쓰는 것. */
    record Item(String name, String brand) {
    }

    /** 이보다 긴 브랜드 이름은 찾지 않는다. */
    private static final int MAX_WORDS = 5;
    private static final Pattern APOSTROPHE = Pattern.compile("['’‘`]");
    private static final Pattern SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}&]+");

    private static final class Stats {
        private int products;
        private int titles;
        private int ownTitles;
    }

    private final Map<String, Stats> brands = new HashMap<>();

    private BrandDictionary() {
    }

    /** 상품을 두 번 훑는다. 처음에 브랜드를 모으고, 다음에 상품명에 그 이름이 얼마나 나오는지 센다. */
    static BrandDictionary of(Iterable<Item> items) {
        BrandDictionary d = new BrandDictionary();
        for (Item doc : items) {
            String brand = normalize(doc.brand());
            if (!brand.isEmpty() && !"unknown".equals(brand)) {
                d.brands.computeIfAbsent(brand, k -> new Stats()).products++;
            }
        }
        for (Item doc : items) {
            String[] words = normalize(doc.name()).split(" ");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < words.length; i++) {
                StringBuilder phrase = new StringBuilder();
                for (int j = i; j < Math.min(words.length, i + MAX_WORDS); j++) {
                    phrase.append(j == i ? "" : " ").append(words[j]);
                    String candidate = phrase.toString();
                    Stats s = d.brands.get(candidate);
                    if (s != null && seen.add(candidate)) {
                        s.titles++;
                        if (candidate.equals(normalize(doc.brand()))) {
                            s.ownTitles++;
                        }
                    }
                }
            }
        }
        return d;
    }

    /** 소문자, 아포스트로피 삭제, 글자·숫자·{@code &} 밖은 한 칸. */
    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = APOSTROPHE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
        return SEPARATOR.matcher(s).replaceAll(" ").strip();
    }

    /** 검색어에 든 브랜드(다듬은 이름). 왼쪽부터 가장 긴 것을 잡고 겹치지 않는다. */
    List<String> detect(String query, Rules rules) {
        String[] words = normalize(query).split(" ");
        List<String> found = new ArrayList<>();
        for (int i = 0; i < words.length; i++) {
            for (int j = Math.min(words.length, i + MAX_WORDS); j > i; j--) {
                String candidate = String.join(" ", List.of(words).subList(i, j));
                Stats s = brands.get(candidate);
                if (s != null && accepts(candidate, s, rules)) {
                    if (!found.contains(candidate)) {
                        found.add(candidate);
                    }
                    i = j - 1;
                    break;
                }
            }
        }
        return found;
    }

    private static boolean accepts(String brand, Stats s, Rules rules) {
        double share = s.titles == 0 ? 1.0 : (double) s.ownTitles / s.titles;
        return s.products >= rules.minProducts() && brand.length() >= rules.minLength() && share >= rules.minTitleShare();
    }
}
