package com.beomsu.becommerce.catalog.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;

/**
 * 브랜드 칸을 더한 구성을 앱의 {@link LuceneProductSearch} 질의 위에 얹어 잰다(#631, ADR-101). 앱은 브랜드를 색인하지 않는다.
 *
 * <pre>
 *   java -cp 시험_클래스패스 ...BrandRankHarness catalog.tsv queries.json out.json grid.json
 * </pre>
 *
 * <p>검색어마다 서로 다른 질의만 한 번씩 돌린다. {@code off} 는 앱의 검색 그대로, {@code always@w} 는 검색어 전체를 브랜드 칸에도
 * 맞춰 보고, {@code match@w@이름} 은 알아본 브랜드만 더한다. {@code detected} 는 기준 번호마다 알아본 브랜드다(없으면 빠진다).
 */
final class BrandRankHarness {

    private static final int TOP = 10;

    /** 브랜드 칸에 따로 더하는 절. 알아본 브랜드는 모든 단어가, 검색어 전체는 한 단어만 맞으면 된다. */
    record BrandClause(String text, boolean allTerms, float boost) {
    }

    private BrandRankHarness() {
    }

    public static void main(String[] args) throws Exception {
        Path catalog = Path.of(args[0]);
        Map<Long, String> brandById = new HashMap<>();
        List<BrandDictionary.Item> items = new ArrayList<>();
        try (Stream<String> lines = Files.lines(catalog)) {
            lines.forEach(line -> {
                String[] v = line.split("\t", -1);                   // 번호, 이름, …, 10번째 칸이 브랜드
                brandById.put(Long.parseLong(v[0]), v[9]);
                items.add(new BrandDictionary.Item(v[1], v[9]));
            });
        }
        ObjectMapper json = new ObjectMapper();
        JsonNode queries = json.readTree(Path.of(args[1]).toFile());
        JsonNode grid = json.readTree(Path.of(args[3]).toFile());
        BrandDictionary brands = BrandDictionary.of(items);
        List<BrandDictionary.Rules> rules = rules(grid);
        ExecutorService pool = Executors.newFixedThreadPool(Integer.getInteger("rank.threads", 4));
        try (LuceneProductSearch lucene = index(LuceneScaleBenchmark.stream(catalog), brandById)) {
            Map<String, Future<Map<String, Object>>> running = new LinkedHashMap<>();
            for (JsonNode q : queries) {
                String text = q.get("q").asText();
                running.put(q.get("id").asText(), pool.submit(() -> variants(lucene, brands, rules, grid, text)));
            }
            Map<String, Object> results = new LinkedHashMap<>();
            for (Map.Entry<String, Future<Map<String, Object>>> e : running.entrySet()) {
                results.put(e.getKey(), e.getValue().get());
            }
            json.writeValue(Path.of(args[2]).toFile(), Map.of("grid", grid, "queries", results));
        } finally {
            pool.shutdown();
        }
    }

    /** 앱의 색인에 브랜드 칸(다듬은 이름)만 더한다. 다른 칸의 통계는 그대로다. */
    static LuceneProductSearch index(Iterable<LuceneProductSearch.Doc> docs, Map<Long, String> brandById) {
        return new LuceneProductSearch(docs, (id, document) ->
                document.add(new TextField("brand", BrandDictionary.normalize(brandById.get(id)), Field.Store.NO)));
    }

    static List<Long> search(LuceneProductSearch lucene, String text, List<BrandClause> brands) {
        Query base = lucene.toQuery(text);
        if (base == null) {
            return List.of();
        }
        if (brands.isEmpty()) {
            return lucene.page(base, 0, TOP).ids();
        }
        BooleanQuery.Builder all = new BooleanQuery.Builder().add(base, BooleanClause.Occur.SHOULD);
        for (BrandClause brand : brands) {
            BooleanQuery.Builder terms = new BooleanQuery.Builder();
            List<String> analyzed = lucene.analyze("brand", brand.text());
            for (String term : analyzed) {
                terms.add(new TermQuery(new Term("brand", term)),
                        brand.allTerms() ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD);
            }
            if (!analyzed.isEmpty()) {
                all.add(new BoostQuery(terms.build(), brand.boost()), BooleanClause.Occur.SHOULD);
            }
        }
        return lucene.page(all.build(), 0, TOP).ids();
    }

    /** 절 상한(1024)을 넘으면 {@code null}. 앱은 이때 {@code like-fields} 로 물러선다. */
    private static List<Long> orFailed(Supplier<List<Long>> search) {
        try {
            return search.get();
        } catch (IndexSearcher.TooManyNestedClauses e) {
            return null;
        }
    }

    private static Map<String, Object> variants(LuceneProductSearch lucene, BrandDictionary brands,
                                                List<BrandDictionary.Rules> rules, JsonNode grid, String text) {
        Map<String, Object> detected = new LinkedHashMap<>();
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (int i = 0; i < rules.size(); i++) {
            List<String> names = brands.detect(text, rules.get(i));
            if (!names.isEmpty()) {
                detected.put(Integer.toString(i), names);
                found.put(String.join("|", names), names);
            }
        }
        Map<String, Object> runs = new HashMap<>();
        runs.put("off", orFailed(() -> lucene.search(text, 0, TOP).ids()));
        for (JsonNode w : grid.get("weights")) {
            float weight = (float) w.asDouble();
            if (grid.path("always").asBoolean(true)) {
                var whole = List.of(new BrandClause(text, false, weight));
                runs.put("always@" + w.asText(), orFailed(() -> search(lucene, text, whole)));
            }
            found.forEach((key, names) -> runs.put("match@" + w.asText() + "@" + key, orFailed(() -> search(lucene, text,
                    names.stream().map(n -> new BrandClause(n, true, weight)).toList()))));
        }
        return Map.of("detected", detected, "runs", runs);
    }

    private static List<BrandDictionary.Rules> rules(JsonNode grid) {
        List<BrandDictionary.Rules> rules = new ArrayList<>();
        for (JsonNode r : grid.get("rules")) {
            rules.add(new BrandDictionary.Rules(r.get("minProducts").asInt(), r.get("minLength").asInt(),
                    r.get("minTitleShare").asDouble()));
        }
        return rules;
    }
}
