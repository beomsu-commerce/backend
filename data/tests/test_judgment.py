import contextlib
import io
import json
import re
import tempfile
import time
import unittest
from datetime import date, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import loader
import common

e11 = loader.experiment("e1-1-join-fanout")
e12 = loader.experiment("e1-2-day-boundary")
e13 = loader.experiment("e1-3-cancel-date")
e14 = loader.experiment("e1-4-analytic-load")


class PercentileTest(unittest.TestCase):
    def test_nearest_rank(self):
        values = list(range(1, 101))
        self.assertEqual([common.percentile(values, p) for p in (50, 95, 99, 100)], [50, 95, 99, 100])
        self.assertEqual(common.percentile([3, 1, 2], 50), 2)

    def test_small_samples_hide_tail(self):
        self.assertIsNone(common.latency_summary([1.0] * 58)["p95"])
        self.assertIsNotNone(common.latency_summary([1.0] * 59)["p95"])
        self.assertIsNone(common.latency_summary([1.0] * 298)["p99"])
        self.assertIsNotNone(common.latency_summary([1.0] * 299)["p99"])


class FanoutTest(unittest.TestCase):
    def test_expected_inflation_per_order(self):
        calc = e11.expected_from_rows(
            orders=[(1, "a", 100), (2, "b", 1000), (3, "unapproved", 7)],
            item_order_ids=[1, 1, 2, 3],
            payments=[(10, "a"), (20, "b"), (30, "unapproved")],
            history_payment_ids=[10, 10, 20, 20, 20, 30],
            approvals=[("a", 100), ("b", 1000)])
        self.assertEqual((calc["inflated"], calc["truth"], calc["order_total"]), (100 * 4 + 1000 * 3, 1100, 1100))

    def test_one_won_difference_is_caught(self):
        self.assertEqual(e11.judge(5000, 5000, 1000, 1000, 900)["원인 확인(1원까지 일치)"], "확인")
        self.assertEqual(e11.judge(5001, 5000, 1000, 1000, 900)["원인 확인(1원까지 일치)"], "불일치")
        self.assertEqual(e11.judge(5000, 5000, 1000, 1001, 900)["고친 쿼리(오차 0원)"], "틀림")

    def test_factor_bounds(self):
        verdict = lambda naive: e11.judge(naive, naive, 1000, 1000, 1000)["가설(4~6배)"]  # noqa: E731
        self.assertEqual([verdict(v) for v in (3999, 4000, 6000, 6001)], ["틀림", "맞음", "맞음", "틀림"])

    def test_zero_truth_is_unmet(self):
        with self.assertRaises(common.Unmet):
            e11.judge(0, 0, 0, 0, 0)


class DayBoundaryTest(unittest.TestCase):
    def test_mismatch_outside_window_is_false(self):
        self.assertEqual(e12.judge([(0, 5, 5), (8, 5, 5), (9, 5, 0)])["가설"], "맞음")
        self.assertEqual(e12.judge([(0, 5, 5), (9, 5, 1)])["가설"], "틀림")

    def test_no_mismatch_is_unmet(self):
        with self.assertRaises(common.Unmet):
            e12.judge([(10, 5, 0)])

    def test_recount_from_rows(self):
        rows = [(datetime(2026, 11, 1, 15, 0), date(2026, 11, 2)), (datetime(2026, 11, 2, 0, 0), date(2026, 11, 2))]
        self.assertEqual(e12.hours_from_rows(rows), [(0, 1, 1), (9, 1, 0)])


class CancelDateTest(unittest.TestCase):
    DAYS = [date(2026, 11, 2)]

    def snap(self, approval, cancel, balance):
        day = self.DAYS[0]
        return {"승인일 기준": {day: approval}, "취소일 기준": {day: cancel}, "현재 잔액 기준": {day: balance}}

    def test_counts_changed_days_per_definition(self):
        result = e13.judge(self.DAYS, {1: self.snap(100, 100, 100), 2: self.snap(80, 100, 80)},
                           self.snap(80, 80, 80))
        self.assertEqual({k: v["값이 바뀐 날"] for k, v in result["verdict"].items()},
                         {"승인일 기준": 1, "취소일 기준": 0, "현재 잔액 기준": 1})

    def test_unequal_final_totals_fail(self):
        with self.assertRaises(RuntimeError):
            e13.judge(self.DAYS, {1: self.snap(1, 1, 1), 2: self.snap(1, 1, 1)}, self.snap(1, 2, 1))

    def test_asks_at_the_end_of_each_business_day(self):
        start, events = datetime(2026, 11, 1, 15), []  # KST 2026-11-02 0시
        run = SimpleNamespace(start=start, counts={}, conn=mock.Mock(),
                              advance=lambda until=None: events.append(until))

        def snapshot(conn):
            events.append("질의")
            return {name: {} for name in e13.DEFINITIONS}

        args = SimpleNamespace(days=2, start_date=date(2026, 11, 2))
        with mock.patch.multiple(common, virtual_run=lambda a: run, connect=mock.DEFAULT, environment=mock.DEFAULT,
                                 check_generated=mock.DEFAULT, dataset_size=mock.DEFAULT), \
                mock.patch.object(e13, "snapshot", snapshot):
            e13.body(args, mock.Mock(data={}))
        day = timedelta(days=1)
        self.assertEqual(events, [start + day, "질의", start + 2 * day, "질의", start + 3 * day, "질의", None, "질의"])


def runs(p95_by_condition, samples=1500, executed=3, achieved=1.0):
    return [{"회차": k, "분석 동시 실행": c, "표본": samples, "지연 p95_ms": p95_by_condition[c][k - 1],
             "주문률 달성": achieved, "분석 쿼리 완료": executed if c else 0}
            for k in (1, 2, 3) for c in (0, 1, 4)]


class AnalyticLoadTest(unittest.TestCase):
    def test_slow_needs_all_three_rounds(self):
        self.assertEqual(e14.judge(runs({0: [10, 11, 10], 1: [12, 12, 12], 4: [20, 22, 20]}))["판정"], "느려짐")
        self.assertNotEqual(e14.judge(runs({0: [10, 11, 10], 1: [12] * 3, 4: [20, 22, 14]}))["판정"], "느려짐")

    def test_difference_must_exceed_spread(self):
        # 배수는 1.5 이상이지만 0개일 때의 흔들림(30)보다 차이가 작다
        self.assertNotEqual(e14.judge(runs({0: [10, 40, 10], 1: [12] * 3, 4: [20, 70, 20]}))["판정"], "느려짐")

    def test_under_target_rounds_are_marked(self):
        verdict = e14.judge(runs({0: [10] * 3, 1: [10] * 3, 4: [10] * 3}, achieved=0.9))
        self.assertEqual(len(verdict["주문률 95% 미달 회차"]), 9)

    def test_unmet_conditions(self):
        flat = {0: [10] * 3, 1: [10] * 3, 4: [10] * 3}
        for bad in (runs(flat, samples=999), runs(flat, executed=0), runs(flat)[:6]):
            with self.assertRaises(common.Unmet):
                e14.judge(bad)

    def test_summary_measures_from_scheduled_arrival(self):
        samples = [(10.0, 10.5, 10.6)] * 60
        status = dict.fromkeys(e14.STATUS, 0)
        got = e14.summarize(samples, [(9.0, 10.2), (10.0, 99.0)], 10.0, 11.0, 60, 60, 2, status, None, 0.5)
        self.assertEqual((got["지연 p95_ms"], got["대기 p95_ms"], got["실행 p95_ms"]), (600.0, 500.0, 100.0))
        self.assertEqual(got["분석 쿼리 완료"], 1)

    def test_late_orders_count_the_wait(self):
        # 10ms 마다 오는 주문을 20ms 씩 걸리는 연결 하나가 받으면 뒤로 갈수록 밀린다. 닫힌 루프로 재면 20ms 로 보인다
        args = SimpleNamespace(workers=1, seed=42)
        with mock.patch.object(common, "connect", return_value=mock.MagicMock()), \
                mock.patch.object(e14, "global_status", return_value=dict.fromkeys(e14.STATUS, 0)), \
                mock.patch.object(e14.loadgen, "place_order", lambda *a, **k: time.sleep(0.02)):
            got = e14.run_load(args, None, 1, rate=100, seconds=0.3, concurrency=0)
        self.assertEqual(got["표본"], 30)
        self.assertGreater(got["지연 최대_ms"], 200)

    def test_rounds_change_order(self):
        self.assertEqual(len(set(e14.ORDERS_OF_ROUND)), 3)
        self.assertTrue(all(sorted(o) == [0, 1, 4] for o in e14.ORDERS_OF_ROUND))


class ExitCodeTest(unittest.TestCase):
    def run_body(self, body):
        with tempfile.TemporaryDirectory() as out:
            args = common.build_parser("t").parse_args(["--out", out])
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = common.run_experiment("t", out, args, body)
            return code, json.loads((Path(out) / "result.json").read_text(encoding="utf-8"))

    def test_codes_and_status(self):
        def unmet(args, report):
            common.require_nonzero({"취소": 0, "결과 모름": 3})

        def broken(args, report):
            raise KeyError("x")

        self.assertEqual(self.run_body(lambda a, r: None)[0], 0)
        code, result = self.run_body(unmet)
        self.assertEqual((code, result["상태"]), (2, "무효"))
        self.assertIn("취소", result["사유"])
        self.assertEqual(self.run_body(broken)[0], 1)

    def test_password_is_not_written(self):
        _, result = self.run_body(lambda a, r: None)
        self.assertNotIn("password", result["인자"])


class ComposeOverrideTest(unittest.TestCase):
    def flags(self, name):
        text = (loader.DATA / "compose" / name).read_text(encoding="utf-8")
        mysql = re.search(r"^  mysql:\n(.*?)(?=^  \w|\Z)", text, re.S | re.M).group(1)
        return re.findall(r"^      - (--\S+)", mysql, re.M)

    def test_override_keeps_every_base_flag(self):
        base = self.flags("compose.yaml")
        override = self.flags("compose.experiments.yaml")
        self.assertTrue(base)
        self.assertEqual(override[:len(base)], base)
        self.assertTrue(override[len(base)].startswith("--innodb-buffer-pool-size="))


if __name__ == "__main__":
    unittest.main()
