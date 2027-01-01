"""E1-3. 취소는 언제의 매출에서 빼야 할까.

    python3 run.py --orders 200000 [--reset]

영업일 D 의 D+0 값은 가상 시계가 D 의 KST 24시에 왔을 때, D+1 값은 하루 더 지난 KST 24시에 DB 에 물어 얻는다.
"""
import sys
import time
from datetime import timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import common  # noqa: E402

DEFINITIONS = {"승인일 기준": "by_approval_date.sql", "취소일 기준": "by_cancel_date.sql",
               "현재 잔액 기준": "by_balance.sql"}


def judge(dates, snapshots, final):
    """snapshots[k]: k 번째 영업일이 끝난 시점(k=1..)의 정의별 {날짜: 값}. final: 남은 사건까지 반영한 값."""
    rows, changed = [], {name: 0 for name in DEFINITIONS}
    for i, day in enumerate(dates):
        for name in DEFINITIONS:
            d0, d1 = snapshots[i + 1][name].get(day, 0), snapshots[i + 2][name].get(day, 0)
            changed[name] += d0 != d1
            rows.append({"영업일": str(day), "정의": name, "D+0": d0, "D+1": d1, "D+1 - D+0": d1 - d0,
                         "마지막 시점": final[name].get(day, 0)})
    totals = {name: sum(final[name].values()) for name in DEFINITIONS}
    if len(set(totals.values())) != 1:
        raise RuntimeError(f"마지막 시점의 전체 합이 정의마다 다르다. 정의나 데이터를 확인한다: {totals}")
    return {"rows": rows, "totals": totals,
            "verdict": {name: {"값이 바뀐 날": n, "전체 날": len(dates),
                               "판정": "바뀌는 정의" if n else "바뀌지 않는 정의"} for name, n in changed.items()}}


def snapshot(conn):
    return {name: {day: int(v) for day, v in common.query(conn, common.sql(HERE, file))}
            for name, file in DEFINITIONS.items()}


def body(args, report):
    run = common.virtual_run(args)
    conn = common.connect(args)
    report.data["환경"] = common.environment(conn, args)

    started = time.monotonic()
    snapshots = {}
    for k in range(1, args.days + 2):
        run.advance(run.start + timedelta(days=k))
        snapshots[k] = snapshot(conn)
    run.advance()
    final = snapshot(conn)
    run.conn.close()
    report.data["load"] = {"seconds": round(time.monotonic() - started, 1), **run.counts}
    report.data["조건 확인"] = common.check_generated(conn)
    report.data["데이터"] = common.dataset_size(conn)

    dates = [args.start_date + timedelta(days=i) for i in range(args.days)]
    result = judge(dates, snapshots, final)
    report.data.update({"판정": result["verdict"], "마지막 시점 전체 합": result["totals"], "날짜별": result["rows"]})

    report.add("판정", common.md_table(["정의", "값이 바뀐 날", "전체 날", "판정"],
                                     [[n, *v.values()] for n, v in result["verdict"].items()]))
    report.add("마지막 시점 전체 합", common.md_table(["정의", "합"], result["totals"].items()))
    report.add("날짜별 값", common.md_table(list(result["rows"][0]), [list(r.values()) for r in result["rows"]]))


def main():
    args = common.build_parser(__doc__).parse_args()
    return common.run_experiment("E1-3. 취소를 빼는 날", HERE, args, body)


if __name__ == "__main__":
    sys.exit(main())
