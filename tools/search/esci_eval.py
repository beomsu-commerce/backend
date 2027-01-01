"""ESCI 의 사람 판정으로 상위 10개를 매긴다(#631). 판정 기준은 이슈에 측정 전에 적었다.

    python3 tools/search/esci_eval.py select TRAIN_RUN DATA_DIR OUT_CHOSEN    # 학습 분할에서 기준과 가중치를 고른다
    python3 tools/search/esci_eval.py grid   CHOSEN OUT_GRID                  # 고른 값만 담은 grid
    python3 tools/search/esci_eval.py report TEST_RUN DATA_DIR CHOSEN         # 시험 분할의 표
    python3 tools/search/esci_eval.py same   RUN_A RUN_B                      # 상위 10개가 다른 질의 수
    python3 tools/search/esci_eval.py scale  OUT_DIR                          # 번갈아 잰 규모 실행의 중앙값과 범위

RUN 은 `LuceneScaleBenchmark rank`(지금 구성) 또는 시험 소스 `BrandRankHarness`(브랜드 구성)의 출력이다. DATA_DIR 은 `esci_prepare.py` 가 만든 폴더다.
표준 라이브러리만 쓴다(CI 의 도구 시험이 패키지 없이 돈다).
"""
import json
import math
import pathlib
import random
import re
import statistics
import sys

K = 10
GAIN = {"E": 1.0, "S": 0.1, "C": 0.01, "I": 0.0}
SEED = 7
RESAMPLES = 10_000
MARGIN = -0.005                      # 그 밖 질의 차이의 95% 구간 아래 끝 하한(이슈 #631)
SEEN = pathlib.Path(__file__).with_name("esci-seen-queries.txt")


def ndcg(ids, labels):
    """ids: 상위 결과의 상품 번호. labels: 상품 번호(문자열) → E·S·C·I. 판정이 없는 상품은 0점이다."""
    dcg = sum(GAIN.get(labels.get(str(p)), 0.0) / math.log2(i + 2) for i, p in enumerate(ids[:K]))
    ideal = sorted((GAIN[v] for v in labels.values()), reverse=True)[:K]
    best = sum(g / math.log2(i + 2) for i, g in enumerate(ideal))
    return dcg / best if best else 0.0


def interval(diffs, seed=SEED, resamples=RESAMPLES):
    """질의 단위 짝 부트스트랩. 평균 차이의 95% 구간(백분위)."""
    if not diffs:
        return (0.0, 0.0)
    rng = random.Random(seed)
    n = len(diffs)
    means = sorted(sum(rng.choices(diffs, k=n)) / n for _ in range(resamples))
    return (means[int(0.025 * (resamples - 1))], means[int(round(0.975 * (resamples - 1)))])


def normalize(text):
    """`BrandDictionary.normalize` 와 같다."""
    s = re.sub(r"['’‘`]", "", text.lower())
    return re.sub(r"(?:[^\w&]|_)+", " ", s).strip()


def detected(query_result, rule):
    """기준 번호 rule 로 알아본 브랜드. 없으면 빈 목록."""
    return query_result["detected"].get(str(rule), [])


def ids_for(query_result, arm, weight=None, rule=None):
    """구성 하나의 상위 결과. 절 상한을 넘어 실패한 검색은 빈 결과로 친다(failed 로 따로 센다)."""
    runs = query_result["runs"]
    if arm == "off":
        key = "off"
    elif arm == "always":
        key = f"always@{label(weight)}"
    else:
        names = detected(query_result, rule)
        key = f"match@{label(weight)}@{'|'.join(names)}" if names else "off"
    return runs[key] or []


def failed(query_result, arm, weight=None, rule=None):
    runs = query_result["runs"]
    if arm == "match" and detected(query_result, rule):
        return runs[f"match@{label(weight)}@{'|'.join(detected(query_result, rule))}"] is None
    return runs["off" if arm != "always" else f"always@{label(weight)}"] is None


def label(weight):
    """grid 에 적은 그대로의 글자(Java 가 같은 글자로 키를 만든다)."""
    return str(int(weight)) if float(weight).is_integer() else str(weight)


def read(path):
    return json.loads(pathlib.Path(path).read_text(encoding="utf-8"))


def seen_queries(path=SEEN):
    out = {"sampled": set(), "printed": set()}
    for line in pathlib.Path(path).read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            kind, qid = line.split()
            out[kind].add(qid)
    return out


# ---------- 고르기(학습 분할) ----------

def pick(candidates):
    """전체 질의 평균 차이가 가장 큰 것. 같으면 가중치가 작은 것, 그다음 기준이 엄한 것."""
    return max(candidates, key=lambda c: (round(c["gain"], 9), -c["weight"], c.get("strictness", ())))


def verdict(brand, other, whole):
    """이슈 #631 의 기준 3(정정 댓글의 셋째 조건 포함). 각 인자는 (평균 차이, 아래 끝, 위 끝)."""
    return {"brand_above_zero": brand[1] > 0, "other_not_worse": other[1] >= MARGIN, "all_above_zero": whole[1] > 0}


def compare(results, qrels, qids, arm, weight, subset_rule):
    """qids 에서 off 대비 차이를 브랜드 질의·그 밖·전체로 나눠 낸다. 브랜드 질의는 subset_rule 로 알아본 것이다."""
    base = {q: ndcg(ids_for(results[q], "off"), qrels[q]) for q in qids}
    value = {q: ndcg(ids_for(results[q], arm, weight, subset_rule), qrels[q]) for q in qids}
    groups = {"brand": [q for q in qids if detected(results[q], subset_rule)],
              "other": [q for q in qids if not detected(results[q], subset_rule)], "all": list(qids)}
    out = {}
    for name, members in groups.items():
        diffs = [value[q] - base[q] for q in members]
        low, high = interval(diffs)
        out[name] = {"n": len(members),
                     "base": statistics.fmean(base[q] for q in members) if members else 0.0,
                     "value": statistics.fmean(value[q] for q in members) if members else 0.0,
                     "diff": [statistics.fmean(diffs) if diffs else 0.0, low, high]}
    out["pass"] = verdict(out["brand"]["diff"], out["other"]["diff"], out["all"]["diff"])
    return out


def select(run, data_dir, out_path):
    grid, results = run["grid"], run["queries"]
    qrels = read(pathlib.Path(data_dir) / "qrels-train.json")
    qids = sorted(qrels)
    base = {q: ndcg(ids_for(results[q], "off"), qrels[q]) for q in qids}
    cache = {}

    def gain(q, key):
        if (q, key) not in cache:
            cache[q, key] = ndcg(results[q]["runs"][key] or [], qrels[q]) - base[q]
        return cache[q, key]

    match, always = [], []
    for w in grid["weights"]:
        always.append({"weight": w, "gain": statistics.fmean(gain(q, f"always@{label(w)}") for q in qids)})
        for i, rules in enumerate(grid["rules"]):
            total = sum(gain(q, f"match@{label(w)}@{'|'.join(detected(results[q], i))}")
                        for q in qids if detected(results[q], i))
            match.append({"weight": w, "rule": i, "gain": total / len(qids),
                          "strictness": (rules["minTitleShare"], rules["minProducts"], rules["minLength"])})
    best_match, best_always = pick(match), pick(always)
    rule = best_match["rule"]
    chosen = {"split": "train", "queries": len(qids), "rules": grid["rules"][rule],
              "match": {"weight": best_match["weight"]}, "always": {"weight": best_always["weight"]}}
    for arm in ("match", "always"):
        chosen[arm]["train"] = compare(results, qrels, qids, arm, chosen[arm]["weight"], rule)
    passing = [a for a in ("match", "always") if all(chosen[a]["train"]["pass"].values())]
    chosen["candidate"] = max(passing, key=lambda a: chosen[a]["train"]["all"]["diff"][0]) if passing else None
    # 고른 근거: 가중치마다 가장 나은 기준, 그리고 고른 가중치에서 기준 축 하나씩 바꾼 값
    chosen["by_weight"] = [{"weight": w,
                            "match": max(m["gain"] for m in match if m["weight"] == w),
                            "always": next(a["gain"] for a in always if a["weight"] == w)} for w in grid["weights"]]
    chosen["by_rule"] = []
    for axis in ("minTitleShare", "minProducts", "minLength"):
        for i, rules in enumerate(grid["rules"]):
            if all(rules[k] == chosen["rules"][k] for k in rules if k != axis):
                m = next(m for m in match if m["rule"] == i and m["weight"] == best_match["weight"])
                chosen["by_rule"].append({"axis": axis, "value": rules[axis], "gain": m["gain"],
                                          "brand_queries": sum(bool(detected(results[q], i)) for q in qids)})
    pathlib.Path(out_path).write_text(json.dumps(chosen, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(chosen, indent=2))


def grid_of(chosen):
    weights = sorted({chosen["match"]["weight"], chosen["always"]["weight"]})
    return {"weights": weights, "always": True, "rules": [chosen["rules"]]}


# ---------- 표(시험 분할) ----------

def judged_share(results, qrels, qids, arm, weight, rule):
    returned = judged = 0
    for q in qids:
        ids = ids_for(results[q], arm, weight, rule)
        returned += len(ids)
        judged += sum(str(p) in qrels[q] for p in ids)
    return (judged / returned if returned else 0.0), returned


def wrong_brand(results, exact_brands, qids, rule):
    """브랜드를 알아봤는데 정답(E) 상품 어디에도 그 브랜드가 없는 질의. 구성을 고르는 데 쓰지 않는다."""
    return [q for q in qids if detected(results[q], rule)
            and not set(detected(results[q], rule)) & {normalize(b) for b in exact_brands.get(q, [])}]


def report(run, data_dir, chosen):
    data = pathlib.Path(data_dir)
    results, qrels = run["queries"], read(data / "qrels-test.json")
    exact = read(data / "exact-brands-test.json")
    seen = seen_queries()
    everything = sorted(qrels)
    sets = {"주 판정(이미 본 2,000개 제외)": [q for q in everything if q not in seen["sampled"]],
            "참고: 출력해 본 9개도 제외": [q for q in everything if q not in seen["sampled"] | seen["printed"]],
            "참고: 전체": everything}
    arms = [("always", "늘 더함"), ("match", "알아봤을 때만")]
    for title, qids in sets.items():
        print(f"\n### {title}: 질의 {len(qids):,}\n")
        print("| 구성 | 묶음 | 질의 | 지금 구성 nDCG@10 | 이 구성 | 차이 [95% 구간] |")
        print("|---|---|---:|---:|---:|---|")
        verdicts = []
        for arm, name in arms:
            w = chosen[arm]["weight"]
            c = compare(results, qrels, qids, arm, w, 0)
            for group, korean in (("brand", "브랜드 질의"), ("other", "그 밖"), ("all", "전체")):
                g = c[group]
                d, low, high = g["diff"]
                print(f"| {name}(가중치 {label(w)}) | {korean} | {g['n']:,} | {g['base']:.4f} | {g['value']:.4f} | "
                      f"{d:+.4f} [{low:+.4f}, {high:+.4f}] |")
            verdicts.append((name, c["pass"]))
        for name, v in verdicts:
            print(f"\n- {name}: 브랜드 질의 > 0 {v['brand_above_zero']}, 그 밖 >= {MARGIN} {v['other_not_worse']}, "
                  f"전체 > 0 {v['all_above_zero']}")

    primary = sets["주 판정(이미 본 2,000개 제외)"]
    # 이미 본 표본은 정답 상품의 브랜드를 보고 뽑았다. 제외하고 남은 브랜드 질의의 구성이 얼마나 달라지는지 적는다
    print("\n### 이미 본 표본과 남은 질의의 브랜드 질의 구성\n")
    print("| 묶음 | 질의 | 브랜드 질의 | 그중 정답(E)에 그 브랜드 없음 |")
    print("|---|---:|---:|---:|")
    for title, qids in (("이미 본 2,000개", [q for q in everything if q in seen["sampled"]]), ("주 판정", primary),
                        ("전체", everything)):
        brand = [q for q in qids if detected(results[q], 0)]
        absent = wrong_brand(results, exact, qids, 0)
        print(f"| {title} | {len(qids):,} | {len(brand):,} | {len(absent):,} ({len(absent) / max(len(brand), 1):.1%}) |")
    print("\n### 판정이 있는 결과의 비율과 실패한 검색(주 판정)\n")
    print("| 구성 | 돌려준 결과 | 판정 있는 비율 | 절 상한 초과 |")
    print("|---|---:|---:|---:|")
    for arm, name in [("off", "지금 구성")] + arms:
        w = chosen[arm]["weight"] if arm != "off" else None
        share, returned = judged_share(results, qrels, primary, arm, w, 0)
        print(f"| {name} | {returned:,} | {share:.1%} | {sum(failed(results[q], arm, w, 0) for q in primary)} |")

    wrong = wrong_brand(results, exact, primary, 0)
    print(f"\n### 알아봤지만 정답(E) 상품에 그 브랜드가 없는 질의(주 판정): {len(wrong):,}\n")
    print("| 구성 | 지금 구성 nDCG@10 | 이 구성 | 차이 [95% 구간] |")
    print("|---|---:|---:|---|")
    base = [ndcg(ids_for(results[q], "off"), qrels[q]) for q in wrong]
    for arm, name in arms:
        values = [ndcg(ids_for(results[q], arm, chosen[arm]["weight"], 0), qrels[q]) for q in wrong]
        diffs = [v - b for v, b in zip(values, base)]
        low, high = interval(diffs)
        print(f"| {name} | {statistics.fmean(base):.4f} | {statistics.fmean(values):.4f} | "
              f"{statistics.fmean(diffs):+.4f} [{low:+.4f}, {high:+.4f}] |" if wrong else f"| {name} | - | - | - |")


# ---------- 두 실행 비교 ----------

def flatten(run):
    """브랜드 grid 가 없는 출력(질의 → id 목록)과 있는 출력을 같은 모양(키 → id 목록)으로."""
    if "grid" not in run:
        return dict(run)
    return {f"{q} {key}": ids for q, r in run["queries"].items() for key, ids in r["runs"].items()}


def same(a, b):
    a, b = flatten(a), flatten(b)
    if a.keys() != b.keys():
        raise SystemExit("두 실행의 질의나 구성이 다르다")
    order = [k for k in a if a[k] != b[k]]
    members = [k for k in order if set(a[k] or []) != set(b[k] or [])]
    return {"compared": len(a), "different": len(order), "different_members": len(members)}


# ---------- 규모 ----------

SCALE_COLUMNS = [("build_ms", "만들기(초)", 1 / 1000), ("index_bytes", "색인(MB)", 1 / (1 << 20)),
                 ("c1_p50_ms", "c1 p50", 1), ("c1_p95_ms", "c1 p95", 1), ("c1_p99_ms", "c1 p99", 1),
                 ("c10_p50_ms", "c10 p50", 1), ("c10_p95_ms", "c10 p95", 1), ("c10_p99_ms", "c10 p99", 1)]


def scale_table(out_dir):
    """`scale-<구성>-<회차>.json` 을 구성마다 모아 중앙값(최소~최대)으로 낸다(단위 ms)."""
    runs = {}
    for path in sorted(pathlib.Path(out_dir).glob("scale-*.json")):
        runs.setdefault(path.stem.rsplit("-", 1)[0].removeprefix("scale-"), []).append(read(path))
    print("| 구성 | 행 | 회 | " + " | ".join(title for _, title, _ in SCALE_COLUMNS) + " |")
    print("|---|---:|---:|" + "---:|" * len(SCALE_COLUMNS))
    for name, rs in runs.items():
        cells = []
        for key, _, factor in SCALE_COLUMNS:
            values = [r[key] * factor for r in rs]
            cells.append(f"{statistics.median(values):.1f} ({min(values):.1f}~{max(values):.1f})")
        print(f"| {name} | {rs[0]['docs']:,} | {len(rs)} | " + " | ".join(cells) + " |")


def main(argv):
    cmd = argv[0]
    if cmd == "select":
        select(read(argv[1]), argv[2], argv[3])
    elif cmd == "grid":
        pathlib.Path(argv[2]).write_text(json.dumps(grid_of(read(argv[1]))), encoding="utf-8")
    elif cmd == "report":
        report(read(argv[1]), argv[2], read(argv[3]))
    elif cmd == "scale":
        scale_table(argv[1])
    elif cmd == "same":
        print(json.dumps(same(read(argv[1]), read(argv[2]))))
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
