"""ESCI 원본 parquet 을 검색 평가 입력으로 바꾼다(#631). 원본 행은 저장소에 두지 않고 작업 폴더에만 만든다.

    pip install pyarrow
    python3 tools/search/esci_prepare.py RAW_DIR OUT_DIR

RAW_DIR 에는 shopping_queries_dataset_{products,examples}.parquet 두 파일이 있어야 한다(https://github.com/amazon-science/esci-data,
Apache-2.0). 해시와 행 수가 다르면 멈춘다.

만드는 것: 상품 TSV(LuceneScaleBenchmark 형식, 10번째 칸이 브랜드), 질의 JSON, 판정 JSON, counts.json.
"""
import collections
import hashlib
import html
import itertools
import json
import pathlib
import random
import re
import sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
from catalog_dump import replicate  # noqa: E402  규모 실험의 복제 방식(ADR-055)을 그대로 쓴다

SHA256 = {
    "shopping_queries_dataset_products.parquet": "25124442d064d64b26f74082d6fa09438d679efc0c183cf28d19064a2b65a265",
    "shopping_queries_dataset_examples.parquet": "4a735b693b4a424a6fc67f5be6e4c811495c488bbf66d02a602d308b2744263a",
}
# 이슈 #631 의 판정 기준 1(정정 댓글 반영). 이름: (질의, 판정, 판정에 나온 상품)
EXPECTED = {"test_small": (8956, 181701, 164900), "test_all": (22458, 425762, 360873)}
FULL_PRODUCTS = 1_215_854
REPLICA_BASE = 105_545      # 지금 카탈로그의 상품 수
SEED = 7
SCALE_QUERIES = 500


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def clean(text):
    """HTML 태그와 엔티티를 걷고 공백을 한 칸으로 줄인다. TSV 를 깨는 탭·줄바꿈도 여기서 사라진다."""
    if not text:
        return ""
    return " ".join(html.unescape(re.sub(r"<[^>]*>", " ", text)).split())


def brand(text):
    b = clean(text)
    return "" if b.lower() == "unknown" else b


def row(pid, name, description, brand_name):
    return {"product_id": pid, "name": name, "description": description, "brand": brand_name}


def write_tsv(rows, path):
    """product_type·분류·색은 빈 값, 가격 0, 재고 있음. 이 자료로 필터 결과를 말하지 않는다."""
    n = 0
    with open(path, "w", encoding="utf-8") as f:
        for r in rows:
            f.write("\t".join([str(r["product_id"]), r["name"], "", r["description"], "", "", "", "0", "1", r["brand"]]) + "\n")
            n += 1
    return n


def dump(obj, path):
    pathlib.Path(path).write_text(json.dumps(obj, ensure_ascii=False), encoding="utf-8")


def main(raw_dir, out_dir):
    import pyarrow.compute as pc
    import pyarrow.parquet as pq

    raw, out = pathlib.Path(raw_dir), pathlib.Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    hashes = {}
    for name, expected in SHA256.items():
        hashes[name] = sha256(raw / name)
        if hashes[name] != expected:
            raise SystemExit(f"해시가 다르다: {name} {hashes[name]}")

    ex = pq.read_table(raw / "shopping_queries_dataset_examples.parquet",
                       columns=["query_id", "query", "product_id", "product_locale", "esci_label", "small_version", "split"],
                       filters=[("product_locale", "=", "us")]).to_pylist()
    sets = {"test_small": [r for r in ex if r["split"] == "test" and r["small_version"] == 1],
            "test_all": [r for r in ex if r["split"] == "test"],
            "train_small": [r for r in ex if r["split"] == "train" and r["small_version"] == 1]}
    judged = {k: {r["product_id"] for r in v} for k, v in sets.items()}
    counts = {"sha256": hashes}
    for k, v in sets.items():
        counts[k] = {"queries": len({r["query_id"] for r in v}), "judgements": len(v), "products": len(judged[k])}
    for k, (q, j, p) in EXPECTED.items():
        got = (counts[k]["queries"], counts[k]["judgements"], counts[k]["products"])
        if got != (q, j, p):
            raise SystemExit(f"{k} 의 질의·판정·상품 수가 다르다: {got} != {(q, j, p)}")
    counts["test_small"]["queries_with_exact"] = len({r["query_id"] for r in sets["test_small"] if r["esci_label"] == "E"})

    t = pq.read_table(raw / "shopping_queries_dataset_products.parquet",
                      columns=["product_id", "product_title", "product_description", "product_brand", "product_locale"],
                      filters=[("product_locale", "=", "us")])
    t = t.take(pc.sort_indices(t, sort_keys=[("product_id", "ascending")]))
    asins = t.column("product_id").to_pylist()
    titles = t.column("product_title").to_pylist()
    descs = t.column("product_description").to_pylist()
    brands = t.column("product_brand").to_pylist()
    del t
    if len(asins) != FULL_PRODUCTS or len(set(asins)) != len(asins):
        raise SystemExit(f"미국 상품 수가 다르거나 겹친다: {len(asins)}")
    # 상품 번호는 ASIN 순서의 1부터. 어느 부분집합이든 같은 상품은 같은 번호다(동점 순서가 번호로 정해진다)
    pid = {a: i + 1 for i, a in enumerate(asins)}
    rows = [row(i + 1, clean(titles[i]), clean(descs[i]), brand(brands[i])) for i in range(len(asins))]
    del titles, descs, brands
    for k, v in judged.items():
        missing = v - pid.keys()
        counts[k]["missing_products"] = len(missing)
        if missing:
            raise SystemExit(f"{k} 판정 상품 {len(missing)}개가 상품표에 없다")
        counts[k]["indexed"] = write_tsv((rows[i - 1] for i in sorted(pid[a] for a in v)), out / f"{k}.tsv")

    counts["full"] = {"indexed": write_tsv(rows, out / "full.tsv"),
                      "empty_brand": sum(not r["brand"] for r in rows),
                      "empty_description": sum(not r["description"] for r in rows)}
    base = sorted(random.Random(SEED).sample(range(len(rows)), REPLICA_BASE))
    copies = -(-FULL_PRODUCTS // REPLICA_BASE)
    counts["replica"] = {"base": REPLICA_BASE, "indexed": write_tsv(
        itertools.islice(replicate([rows[i] for i in base], copies), FULL_PRODUCTS), out / "replica.tsv")}

    for k, name in (("test_small", "test"), ("train_small", "train")):
        queries, qrels = {}, collections.defaultdict(dict)
        for r in sets[k]:
            queries[r["query_id"]] = r["query"]
            qrels[r["query_id"]][str(pid[r["product_id"]])] = r["esci_label"]
        dump([{"id": q, "q": queries[q]} for q in sorted(queries)], out / f"queries-{name}.json")
        dump(qrels, out / f"qrels-{name}.json")
        # 정답 상품의 브랜드. 결과 해석에만 쓰고 구성을 고르는 데는 쓰지 않는다
        dump({q: sorted({rows[int(p) - 1]["brand"] for p, label in j.items() if label == "E"}) for q, j in qrels.items()},
             out / f"exact-brands-{name}.json")
        if k == "test_small":
            sample = random.Random(SEED).sample(sorted(queries), SCALE_QUERIES)
            dump([{"q": queries[q]} for q in sample], out / "queries-scale.json")

    dump(counts, out / "counts.json")
    print(json.dumps(counts, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
