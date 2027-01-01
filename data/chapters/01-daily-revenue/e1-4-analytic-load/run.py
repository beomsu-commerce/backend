"""E1-4. 분석 쿼리가 결제 쓰기를 느리게 할까.

    python3 run.py --orders 200000 --rate 50 --seconds 30 [--reset]

주문 트랜잭션을 열린 루프로 건다. 도착 시각은 1/rate 간격으로 미리 정하고 지연은 그 시각부터 잰다.
분석 쿼리는 E1-1의 부푸는 쿼리를 정한 개수만큼 쉬지 않고 돌린다.
"""
import itertools
import random
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import common  # noqa: E402
from common import loadgen  # noqa: E402

ANALYTIC_SQL = HERE.parent / "e1-1-join-fanout" / "naive.sql"
ORDERS_OF_ROUND = ((0, 1, 4), (1, 4, 0), (4, 0, 1))
MIN_SAMPLES = 1000
STATUS = ("Innodb_rows_read", "Innodb_buffer_pool_read_requests", "Innodb_buffer_pool_reads")


def judge(runs):
    """3회 모두 p95(4) >= 1.5 × p95(0) 이고 차이가 0개일 때 회차 사이의 흔들림(최댓값 - 최솟값)보다 커야 느려짐."""
    for r in runs:
        if r["표본"] < MIN_SAMPLES:
            raise common.Unmet(f"{r['회차']}회차 분석 {r['분석 동시 실행']}개의 표본이 {r['표본']}개")
        if r["분석 동시 실행"] and not r["분석 쿼리 완료"]:
            raise common.Unmet(f"{r['회차']}회차 분석 {r['분석 동시 실행']}개에서 분석 쿼리가 한 번도 끝나지 않았다")
    p95 = {(r["회차"], r["분석 동시 실행"]): r["지연 p95_ms"] for r in runs}
    rounds = sorted({r["회차"] for r in runs})
    if len(rounds) != 3 or any((k, c) not in p95 for k in rounds for c in (0, 1, 4)):
        raise common.Unmet("0, 1, 4개를 3회씩 채우지 못했다")
    base = [p95[(k, 0)] for k in rounds]
    spread = max(base) - min(base)
    rows = [{"회차": k, "p95 0개_ms": p95[(k, 0)], "p95 4개_ms": p95[(k, 4)],
             "배수": round(p95[(k, 4)] / p95[(k, 0)], 3), "차이_ms": round(p95[(k, 4)] - p95[(k, 0)], 2),
             "1.5배 이상": p95[(k, 4)] >= 1.5 * p95[(k, 0)], "흔들림보다 큼": p95[(k, 4)] - p95[(k, 0)] > spread}
            for k in rounds]
    slow = all(r["1.5배 이상"] and r["흔들림보다 큼"] for r in rows)
    under = [f"{r['회차']}회차 {r['분석 동시 실행']}개" for r in runs if r["주문률 달성"] < 0.95]
    return {"판정": "느려짐" if slow else "느려짐으로 판정하지 않음", "0개 p95 흔들림_ms": round(spread, 2),
            "주문률 95% 미달 회차": under, "회차별": rows}


def cpu_ticks():
    """(전체, 쉰 시간). /proc/stat 이 없으면 None."""
    try:
        with open("/proc/stat", encoding="utf-8") as fh:
            values = [int(v) for v in fh.readline().split()[1:]]
    except OSError:
        return None
    return sum(values[:8]), values[3] + values[4]  # guest 는 user 에 이미 들어 있다


def cpu_percent(before, after):
    if not before or not after or after[0] == before[0]:
        return None
    return round(100 * (1 - (after[1] - before[1]) / (after[0] - before[0])), 1)


def global_status(conn):
    rows = common.query(conn, "SHOW GLOBAL STATUS WHERE Variable_name IN %s", (STATUS,))
    found = {k: int(v) for k, v in rows}
    if set(found) != set(STATUS):
        raise RuntimeError(f"SHOW GLOBAL STATUS 에 없는 값: {set(STATUS) - set(found)}")
    return found


def run_load(args, monitor, run_id, rate, seconds, concurrency):
    """주문 rate*seconds 건을 열린 루프로 넣는다. 지연은 예정 도착 시각부터."""
    options = loadgen.build_parser().parse_args([])
    total = round(rate * seconds)
    analytic_sql = common.sql(ANALYTIC_SQL.parent, ANALYTIC_SQL.name)
    workers = [common.connect(args, autocommit=False) for _ in range(args.workers)]
    readers = [common.connect(args) for _ in range(concurrency)]
    next_index = itertools.count()
    stop = threading.Event()
    samples, analytics, errors = [], [], []
    t0 = time.perf_counter() + 1.0

    def order_worker(conn):
        try:
            while not stop.is_set():
                i = next(next_index)
                if i >= total:
                    return
                scheduled = t0 + i / rate
                delay = scheduled - time.perf_counter()
                if delay > 0:
                    time.sleep(delay)
                begin = time.perf_counter()
                key = f"E4{run_id:02d}{i:010d}"  # 회차 사이에 겹치지 않는 주문번호
                with conn.cursor() as cur:
                    # 주문 내용은 도착 번호로만 정해져 조건이 달라도 같다
                    loadgen.place_order(cur, random.Random(f"{args.seed}:e1-4:{i}"), options, options.products,
                                        new_id=lambda: key)
                conn.commit()
                samples.append((scheduled, begin, time.perf_counter()))
        except Exception as e:  # 재시도하지 않는다. 한 건이라도 실패하면 회차 전체가 오류다
            errors.append(e)
            stop.set()

    def analytic_worker(conn):
        try:
            while not stop.is_set():
                begin = time.perf_counter()
                common.query(conn, analytic_sql)
                analytics.append((begin, time.perf_counter()))
        except Exception as e:
            errors.append(e)
            stop.set()

    readers_threads = [threading.Thread(target=analytic_worker, args=(c,)) for c in readers]
    order_threads = [threading.Thread(target=order_worker, args=(c,)) for c in workers]
    for t in readers_threads + order_threads:
        t.start()
    time.sleep(max(0.0, t0 - time.perf_counter()))
    status0, cpu0, proc0 = global_status(monitor), cpu_ticks(), time.process_time()
    for t in order_threads:
        t.join()
    finished = time.perf_counter()
    status1, cpu1, proc1 = global_status(monitor), cpu_ticks(), time.process_time()
    stop.set()
    for t in readers_threads:
        t.join()  # 돌던 분석 쿼리가 끝난 뒤 다음 회차로 간다
    for c in workers + readers:
        c.close()
    if errors:
        raise errors[0]
    return summarize(samples, analytics, t0, finished, rate, total, args.workers,
                     {k: status1[k] - status0[k] for k in STATUS}, cpu_percent(cpu0, cpu1), proc1 - proc0)


def summarize(samples, analytics, t0, finished, rate, total, workers, status, cpu, process_cpu):
    wall = finished - t0
    latency = common.latency_summary([(end - s) * 1000 for s, _, end in samples])
    waited = common.latency_summary([(begin - s) * 1000 for s, begin, _ in samples])
    executed = common.latency_summary([(end - begin) * 1000 for _, begin, end in samples])
    in_window = [end - begin for begin, end in analytics if t0 < end <= finished]
    requests = status["Innodb_buffer_pool_read_requests"]
    achieved = len(samples) / max(wall, total / rate)
    return {"표본": len(samples), "예정 주문률": rate, "달성 주문률": round(achieved, 2),
            "주문률 달성": round(achieved / rate, 4),
            "지연 p50_ms": latency["p50"], "지연 p95_ms": latency["p95"], "지연 p99_ms": latency["p99"],
            "지연 최대_ms": latency["max"],
            "대기 p50_ms": waited["p50"], "대기 p95_ms": waited["p95"], "대기 최대_ms": waited["max"],
            "실행 p50_ms": executed["p50"], "실행 p95_ms": executed["p95"], "실행 p99_ms": executed["p99"],
            "작업자 사용률": round(sum(end - begin for _, begin, end in samples) / (workers * wall), 4),
            "파이썬 CPU_코어": round(process_cpu / wall, 3),
            "장비 CPU_%": cpu,
            "분석 쿼리 완료": len(in_window),
            "분석 쿼리 중앙값_ms": round(common.percentile(in_window, 50) * 1000, 1) if in_window else None,
            "읽은 행": status["Innodb_rows_read"],
            "버퍼 풀 히트율": round(1 - status["Innodb_buffer_pool_reads"] / requests, 6) if requests else None}


def body(args, report):
    if round(args.rate * args.seconds) < MIN_SAMPLES:
        raise common.Unmet(f"rate × seconds 가 {MIN_SAMPLES} 미만")
    common.load_all(args, report)
    monitor = common.connect(args)
    report.data["환경"] = common.environment(monitor, args)
    report.data["조건 확인"] = common.check_generated(monitor)
    report.data["데이터"] = common.dataset_size(monitor)

    analytic = common.sql(ANALYTIC_SQL.parent, ANALYTIC_SQL.name)
    common.query(monitor, analytic)  # 데우기
    before = global_status(monitor)
    common.query(monitor, analytic)
    rows_per_query = global_status(monitor)["Innodb_rows_read"] - before["Innodb_rows_read"]
    run_load(args, monitor, 0, args.rate, args.warmup_seconds, 0)  # 데우기, 결과에 넣지 않음

    runs, run_id = [], 0
    for number, order in enumerate(ORDERS_OF_ROUND, 1):
        for concurrency in order:
            run_id += 1
            measured = run_load(args, monitor, run_id, args.rate, args.seconds, concurrency)
            runs.append({"회차": number, "분석 동시 실행": concurrency, **measured})
            report.data["측정"] = runs
            print(runs[-1], file=sys.stderr, flush=True)

    columns = list(runs[0])
    report.add("원자료(실행한 순서)", common.md_table(columns, [list(r.values()) for r in runs]))
    report.data["분석 쿼리 1회가 읽은 행"] = rows_per_query
    verdict = judge(runs)
    report.data["판정"] = verdict
    report.add("판정", common.md_table(list(verdict["회차별"][0]), [list(r.values()) for r in verdict["회차별"]])
               + "\n\n" + common.md_table(["항목", "값"], [
                   ["판정", verdict["판정"]], ["0개 p95 흔들림_ms", verdict["0개 p95 흔들림_ms"]],
                   ["주문률 95% 미달 회차", ", ".join(verdict["주문률 95% 미달 회차"]) or "없음"],
                   ["분석 쿼리 1회가 읽은 행", rows_per_query]]))
    report.add("읽는 법", "\n".join((
        "- 부하 생성기와 MySQL 이 한 장비를 나눠 씀. 이 도구는 CPU 경합과 DB 안의 경합을 가르지 못함",
        "- 대기 시간이 크거나 파이썬 CPU 가 1코어에 가까우면 지연에 부하 생성기의 한계가 섞여 있음",
        "- 읽은 행은 장비 전체 값(SHOW GLOBAL STATUS 의 차이)이라 주문 쓰기가 읽은 행도 들어 있음")))


def main():
    ap = common.build_parser(__doc__)
    ap.add_argument("--rate", type=float, default=50, help="초당 주문 도착 수")
    ap.add_argument("--seconds", type=float, default=30, help="회차 하나의 길이")
    ap.add_argument("--warmup-seconds", type=float, default=10)
    ap.add_argument("--workers", type=int, default=16, help="주문 트랜잭션을 실행하는 연결 수")
    args = ap.parse_args()
    return common.run_experiment("E1-4. 분석 쿼리와 주문 쓰기", HERE, args, body)


if __name__ == "__main__":
    sys.exit(main())
