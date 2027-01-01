import unittest
from collections import defaultdict
from datetime import date, datetime, timedelta

import loader  # noqa: F401
import loadgen
from fakedb import FakeDb

START = date(2026, 11, 2)


def make(seed=42, orders=600, days=3, **options):
    args = loadgen.build_parser().parse_args([])
    args.seed, args.products, args.sellers = seed, 20, 3
    for name, value in options.items():
        setattr(args, name, value)
    db = FakeDb()
    return db, loadgen.VirtualRun(db, args, orders, START, days, batch=50)


def generate(**kw):
    db, run = make(**kw)
    run.advance()
    return db, run


def records(db):
    return [p for s, p in db.log if s.startswith("INSERT INTO internal_records")]


def history(db):
    return [p for s, p in db.log if s.startswith("INSERT INTO payment_history")]


class VirtualClockTest(unittest.TestCase):
    def test_same_seed_writes_same_rows(self):
        self.assertEqual(generate()[0].log, generate()[0].log)

    def test_other_seed_writes_other_rows(self):
        self.assertNotEqual(generate()[0].log, generate(seed=43)[0].log)

    def test_events_happen_in_virtual_time_order(self):
        db, _ = generate()
        times = [p[5] for p in history(db)]
        self.assertEqual(times, sorted(times))

    def test_cancel_never_precedes_approval(self):
        db, run = generate(cancel_rate=1.0)
        approved = {}
        for order_no, *rest in records(db):
            if len(rest) == 4:  # 취소: (seq, amount, recorded_at, trade_date)
                self.assertGreater(rest[2], approved[order_no])
            else:               # 승인: seq 0 은 문장에 들어 있다 (amount, recorded_at, trade_date)
                approved[order_no] = rest[1]
        self.assertEqual(run.counts["cancels"], len(approved))

    def test_unknown_and_next_day_cancels_exist(self):
        db, run = generate()
        self.assertGreater(run.counts["unknown"], 0)
        self.assertEqual(run.counts["unknown"], run.counts["resolved"])
        approval_day, later = {}, 0
        for order_no, *rest in records(db):
            if len(rest) == 4:
                later += rest[3] > approval_day[order_no]
            else:
                approval_day[order_no] = rest[2]
        self.assertGreater(later, 0)

    def test_orders_cover_the_window_in_kst(self):
        db, run = generate()
        self.assertEqual(run.start, datetime(2026, 11, 1, 15))
        per_day = defaultdict(int)
        for s, p in db.log:
            if s.startswith("INSERT INTO orders"):
                per_day[loadgen.kst_date(p[3])] += 1
        self.assertEqual(dict(per_day), {START + timedelta(days=i): 200 for i in range(3)})

    def test_pausing_at_midnight_changes_nothing(self):
        whole, _ = generate()
        db, run = make()
        for k in range(1, 5):
            boundary = run.start + timedelta(days=k)
            before = len(db.log)
            run.advance(boundary)
            self.assertTrue(all(p[5] < boundary for s, p in db.log[before:]
                                if s.startswith("INSERT INTO payment_history")))
        run.advance()
        self.assertEqual(db.log, whole.log)

    def test_real_clock_returns_after_virtual_run(self):
        generate(orders=5, days=1)
        self.assertGreater(loadgen.now_utc(), datetime(2026, 12, 1))

    def test_refuses_non_empty_source(self):
        db, run = make()
        db.orders = 1
        with self.assertRaises(RuntimeError):
            run.advance()

    def test_refuses_future_window(self):
        args = loadgen.build_parser().parse_args([])
        with self.assertRaises(ValueError):
            loadgen.VirtualRun(FakeDb(), args, 10, date(2999, 1, 1), 1)


if __name__ == "__main__":
    unittest.main()
