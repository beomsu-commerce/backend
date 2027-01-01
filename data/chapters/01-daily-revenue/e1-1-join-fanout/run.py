"""E1-1. 조인 한 번에 매출이 얼마나 부풀까.

    python3 run.py --orders 200000 [--reset]
"""
import sys
import time
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import common  # noqa: E402

RUNS = 10


def expected_from_rows(orders, item_order_ids, payments, history_payment_ids, approvals):
    """표를 따로 읽은 행으로 계산한다. 쿼리의 조인을 거치지 않는다."""
    items = Counter(item_order_ids)
    order_of = dict(payments)
    histories = Counter(order_of[p] for p in history_payment_ids)
    approved = {order_no for order_no, _ in approvals}
    inflated = total = 0
    fanout = Counter()
    for order_id, order_no, amount in orders:
        if order_no not in approved:
            continue
        rows = items[order_id] * histories[order_no]
        inflated += amount * rows
        total += amount
        fanout[(items[order_id], histories[order_no])] += 1
    return {"truth": sum(a for _, a in approvals), "order_total": total,
            "inflated": inflated, "approved": len(approved), "fanout": fanout}


def judge(naive, expected, truth, preaggregated, distinct):
    if truth <= 0:
        raise common.Unmet("승인 금액 합계가 0")
    factor = naive / truth
    return {"부푼 합계(쿼리)": naive, "부푼 합계(주문별 계산)": expected, "정답": truth,
            "원인 확인(1원까지 일치)": "확인" if naive == expected else "불일치",
            "원인 차이_원": naive - expected,
            "부푼 배수": round(factor, 4),
            "가설(4~6배)": "맞음" if 4 * truth <= naive <= 6 * truth else "틀림",
            "미리 집계 오차_원": preaggregated - truth,
            "고친 쿼리(오차 0원)": "맞음" if preaggregated == truth else "틀림",
            "SUM(DISTINCT) 오차_원": distinct - truth,
            "SUM(DISTINCT) 오차율": round((distinct - truth) / truth, 6)}


def timed(conn, statement):
    common.query(conn, statement)  # 데우기
    values, millis = set(), []
    for _ in range(RUNS):
        started = time.perf_counter()
        values.add(common.scalar(conn, statement))
        millis.append((time.perf_counter() - started) * 1000)
    if len(values) != 1:
        raise RuntimeError(f"같은 쿼리가 다른 값을 냈다: {values}")
    return values.pop(), {"중앙값_ms": round((sorted(millis)[4] + sorted(millis)[5]) / 2, 2),
                          "최솟값_ms": round(min(millis), 2), "최댓값_ms": round(max(millis), 2)}


def body(args, report):
    common.load_all(args, report)
    conn = common.connect(args)
    report.data["환경"] = common.environment(conn, args)
    report.data["조건 확인"] = common.check_generated(conn)
    report.data["데이터"] = common.dataset_size(conn)

    read = lambda name: common.query(conn, common.sql(HERE, name))  # noqa: E731
    calc = expected_from_rows(read("read_orders.sql"), [r[0] for r in read("read_order_items.sql")],
                              read("read_payments.sql"), [r[0] for r in read("read_payment_history.sql")],
                              read("read_approvals.sql"))
    truth = common.scalar(conn, common.sql(HERE, "truth.sql"))
    if not truth == calc["truth"] == calc["order_total"]:
        raise RuntimeError(f"정답이 서로 다르다: SQL {truth}, 승인 행 {calc['truth']}, 주문 금액 {calc['order_total']}")

    values, times = {}, {}
    for name in ("naive", "preaggregated", "sum_distinct"):
        values[name], times[name] = timed(conn, common.sql(HERE, f"{name}.sql"))
    verdict = judge(values["naive"], calc["inflated"], truth, values["preaggregated"], values["sum_distinct"])
    fanout = [{"상품 줄": i, "상태 이력": h, "주문": n} for (i, h), n in sorted(calc["fanout"].items())]
    plans = {name: common.query(conn, "EXPLAIN ANALYZE " + common.sql(HERE, f"{name}.sql"))[0][0]
             for name in ("naive", "preaggregated")}
    report.data.update({"판정": verdict, "실행 시간": times, "주문당 행 수 분포": fanout, "실행 계획": plans})

    report.add("판정", common.md_table(["항목", "값"], verdict.items()))
    report.add(f"실행 시간(데운 뒤 {RUNS}회)", common.md_table(
        ["쿼리", "중앙값 ms", "최솟값 ms", "최댓값 ms"], [[n, *t.values()] for n, t in times.items()]))
    report.add("주문당 행 수 분포", common.md_table(
        ["상품 줄", "상태 이력", "주문"], [list(r.values()) for r in fanout]))
    report.add("실행 계획", "\n\n".join(f"{n}\n\n```\n{p}\n```" for n, p in plans.items()))


def main():
    args = common.build_parser(__doc__).parse_args()
    return common.run_experiment("E1-1. 조인으로 부푸는 매출", HERE, args, body)


if __name__ == "__main__":
    sys.exit(main())
