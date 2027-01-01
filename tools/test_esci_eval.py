#!/usr/bin/env python3
"""ESCI 검색 평가(#631)의 계산과 입력 변환을 고정한다. 원본 자료 없이 손으로 만든 몇 행으로 돈다.

    python3 -m unittest discover -s tools -p 'test_*.py'
"""
import math
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "search"))

import esci_eval  # noqa: E402
import esci_prepare  # noqa: E402


def result(runs, detected=None):
    return {"runs": runs, "detected": detected or {}}


class NdcgTest(unittest.TestCase):
    def test_gains_and_discount(self):
        labels = {"1": "E", "2": "S", "3": "C", "4": "I"}
        ideal = 1 + 0.1 / math.log2(3) + 0.01 / math.log2(4)
        self.assertAlmostEqual(esci_eval.ndcg([1, 2, 3, 4], labels), 1.0)
        self.assertAlmostEqual(esci_eval.ndcg([2, 1], labels), (0.1 + 1 / math.log2(3)) / ideal)

    def test_unjudged_result_scores_zero_but_keeps_its_slot(self):
        self.assertAlmostEqual(esci_eval.ndcg([9, 1], {"1": "E"}), 1 / math.log2(3))

    def test_only_ten_results_count_and_ideal_uses_ten(self):
        labels = {str(i): "E" for i in range(1, 13)}
        self.assertAlmostEqual(esci_eval.ndcg(list(range(1, 11)), labels), 1.0)
        self.assertEqual(esci_eval.ndcg([*range(100, 110), 1], labels), 0.0)

    def test_no_gain_to_get(self):
        self.assertEqual(esci_eval.ndcg([1], {"1": "I"}), 0.0)


class IntervalTest(unittest.TestCase):
    def test_constant_difference_has_no_width(self):
        low, high = esci_eval.interval([0.25] * 40, resamples=200)
        self.assertAlmostEqual(low, 0.25)
        self.assertAlmostEqual(high, 0.25)

    def test_same_seed_same_interval_around_the_mean(self):
        diffs = [0.0, 0.1, -0.05, 0.3, 0.2, 0.0, 0.1]
        low, high = esci_eval.interval(diffs, resamples=2000)
        self.assertEqual((low, high), esci_eval.interval(diffs, resamples=2000))
        self.assertLess(low, sum(diffs) / len(diffs))
        self.assertGreater(high, sum(diffs) / len(diffs))

    def test_verdict_needs_all_three(self):
        good = (0.02, 0.01, 0.03)
        self.assertTrue(all(esci_eval.verdict(good, (0.0, -0.005, 0.005), good).values()))
        self.assertFalse(esci_eval.verdict((0.02, 0.0, 0.03), good, good)["brand_above_zero"])
        self.assertFalse(esci_eval.verdict(good, (0.0, -0.0051, 0.01), good)["other_not_worse"])
        self.assertFalse(esci_eval.verdict(good, good, (0.001, -0.001, 0.002))["all_above_zero"])


class ArmTest(unittest.TestCase):
    def test_match_arm_keeps_current_results_when_no_brand_is_seen(self):
        r = result({"off": [1], "always@2": [2], "match@2@acme": [3]}, {"1": ["acme"]})
        self.assertEqual(esci_eval.ids_for(r, "match", 2, 0), [1])
        self.assertEqual(esci_eval.ids_for(r, "match", 2.0, 1), [3])
        self.assertEqual(esci_eval.ids_for(r, "always", 2, 0), [2])

    def test_failed_search_is_empty_and_counted(self):
        r = result({"off": None})
        self.assertEqual(esci_eval.ids_for(r, "off"), [])
        self.assertTrue(esci_eval.failed(r, "off"))
        self.assertTrue(esci_eval.failed(r, "match", 1, 0))

    def test_brand_queries_are_split_by_detection_alone(self):
        results = {"1": result({"off": [2, 1], "match@1@acme": [1, 2]}, {"0": ["acme"]}),
                   "2": result({"off": [2, 1]})}
        qrels = {"1": {"1": "E"}, "2": {"1": "E"}}
        c = esci_eval.compare(results, qrels, ["1", "2"], "match", 1, 0)
        self.assertEqual((c["brand"]["n"], c["other"]["n"], c["all"]["n"]), (1, 1, 2))
        self.assertAlmostEqual(c["brand"]["diff"][0], 1 - 1 / math.log2(3))
        self.assertEqual(c["other"]["diff"], [0.0, 0.0, 0.0])

    def test_wrong_brand_compares_normalized_names(self):
        results = {"1": result({}, {"0": ["levis"]}), "2": result({}, {"0": ["ring"]}), "3": result({})}
        exact = {"1": ["Levi's"], "2": ["Acme"]}
        self.assertEqual(esci_eval.wrong_brand(results, exact, ["1", "2", "3"], 0), ["2"])

    def test_pick_prefers_gain_then_smaller_weight_then_stricter_rule(self):
        picked = esci_eval.pick([{"weight": 2, "gain": 0.1, "strictness": (0.1,)},
                                 {"weight": 1, "gain": 0.1, "strictness": (0.1,)},
                                 {"weight": 1, "gain": 0.1, "strictness": (0.5,)},
                                 {"weight": 1, "gain": 0.09, "strictness": (0.9,)}])
        self.assertEqual((picked["weight"], picked["strictness"]), (1, (0.5,)))

    def test_same_counts_order_and_member_changes(self):
        self.assertEqual(esci_eval.same({"1": [1, 2], "2": [1], "3": [1]}, {"1": [2, 1], "2": [2], "3": [1]}),
                         {"compared": 3, "different": 2, "different_members": 1})


class PrepareTest(unittest.TestCase):
    def test_html_and_line_breaks_are_removed(self):
        self.assertEqual(esci_prepare.clean("<b>Soft</b><br>cotton\t&amp;\nlinen"), "Soft cotton & linen")
        self.assertEqual(esci_prepare.clean(None), "")

    def test_unknown_brand_is_empty(self):
        self.assertEqual(esci_prepare.brand(" Unknown "), "")
        self.assertEqual(esci_prepare.brand("Acme"), "Acme")

    def test_tsv_has_brand_in_the_tenth_column(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "c.tsv"
            self.assertEqual(esci_prepare.write_tsv([esci_prepare.row(1, "name", "desc", "Acme")], path), 1)
            self.assertEqual(path.read_text(encoding="utf-8"), "1\tname\t\tdesc\t\t\t\t0\t1\tAcme\n")

    def test_seen_queries_file(self):
        seen = esci_eval.seen_queries()
        self.assertEqual((len(seen["sampled"]), len(seen["printed"])), (2000, 9))
        self.assertFalse(seen["sampled"] & seen["printed"])


if __name__ == "__main__":
    unittest.main()
