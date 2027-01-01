"""E1-2. 어제는 몇 시부터 몇 시까지일까.

    python3 run.py --orders 200000 [--reset]
"""
import sys
from collections import Counter
from datetime import timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import common  # noqa: E402


def judge(hours):
    """hours: (KST 시, 전체 행, 날짜가 다른 행). KST 0시 이상 9시 미만 밖에서 한 건이라도 나오면 틀림."""
    mismatched = sum(m for _, _, m in hours)
    if not mismatched:
        raise common.Unmet("UTC 날짜와 trade_date 가 다른 행이 0건")
    outside = sum(m for h, _, m in hours if not 0 <= h < 9)
    return {"전체 행": sum(n for _, n, _ in hours), "날짜가 다른 행": mismatched,
            "KST 0시~9시 행": sum(n for h, n, _ in hours if h < 9),
            "KST 0시~9시 밖의 다른 행": outside,
            "가설": "맞음" if outside == 0 else "틀림"}


def hours_from_rows(rows):
    total, mismatched = Counter(), Counter()
    for recorded_at, trade_date in rows:
        hour = (recorded_at + timedelta(hours=9)).hour
        total[hour] += 1
        mismatched[hour] += recorded_at.date() != trade_date
    return [(h, total[h], mismatched[h]) for h in sorted(total)]


def compare_days(utc_days, trade_days):
    """날짜 -> (건수, 금액) 두 벌을 날짜별 차이로 놓는다."""
    rows = []
    for day in sorted(set(utc_days) | set(trade_days)):
        u, t = utc_days.get(day, (0, 0)), trade_days.get(day, (0, 0))
        rows.append({"날짜": str(day), "UTC 건수": u[0], "trade_date 건수": t[0], "건수 차이": u[0] - t[0],
                     "UTC 금액": u[1], "trade_date 금액": t[1], "금액 차이": u[1] - t[1]})
    return rows


def body(args, report):
    common.load_all(args, report)
    conn = common.connect(args)
    report.data["환경"] = common.environment(conn, args)
    report.data["조건 확인"] = common.check_generated(conn)
    report.data["데이터"] = common.dataset_size(conn)

    read = lambda name: common.query(conn, common.sql(HERE, name))  # noqa: E731
    hours = [(int(h), int(n), int(m)) for h, n, m in read("mismatch_by_kst_hour.sql")]
    if hours != hours_from_rows(read("read_records.sql")):
        raise RuntimeError("SQL 의 시간대별 집계와 행을 읽어 센 값이 다르다")
    verdict = judge(hours)
    days = compare_days({d: (int(n), int(a)) for d, n, a in read("by_utc_date.sql")},
                        {d: (int(n), int(a)) for d, n, a in read("by_trade_date.sql")})
    report.data.update({"판정": verdict, "날짜별": days,
                        "KST 시간대별": [{"시": h, "전체": n, "날짜가 다름": m} for h, n, m in hours]})

    report.add("판정", common.md_table(["항목", "값"], verdict.items()))
    report.add("날짜별 차이", "주문이 하루에 고르게 들어온 조건. 첫 날짜와 끝 날짜는 적재 구간의 가장자리라 일부만 들어 있음\n\n"
               + common.md_table(list(days[0]), [list(r.values()) for r in days]))
    report.add("KST 시간대별", common.md_table(["KST 시", "전체 행", "날짜가 다른 행"], hours))


def main():
    args = common.build_parser(__doc__).parse_args()
    return common.run_experiment("E1-2. 하루의 경계", HERE, args, body)


if __name__ == "__main__":
    sys.exit(main())
