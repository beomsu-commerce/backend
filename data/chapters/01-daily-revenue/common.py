"""1장 실험 넷이 함께 쓰는 코드: 접속, 데이터 적재, 조건 확인, 장비 정보, 결과 파일.

종료 코드
  0  판정까지 계산함. 가설이 틀린 것도 여기에 들어간다.
  2  조건 미달(취소, 결과 모름, 날짜를 넘긴 취소가 0건, 표본 부족 등). 그 회차는 무효.
  1  실행 오류.
"""

import argparse
import json
import math
import os
import platform
import subprocess
import sys
import time
import traceback
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path

import pymysql

CHAPTER = Path(__file__).resolve().parent
DATA = CHAPTER.parents[1]
sys.path.insert(0, str(DATA / "loadgen"))

import loadgen  # noqa: E402

EXIT_OK, EXIT_ERROR, EXIT_UNMET = 0, 1, 2

TABLES = ("settlements", "settlement_items", "internal_records", "payment_history",
          "payments", "order_items", "orders", "products")


class Unmet(Exception):
    """실험 조건이 성립하지 않아 판정할 수 없다."""


def build_parser(description, orders=200_000):
    env = os.environ.get
    ap = argparse.ArgumentParser(description=description, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default=env("BCD_HOST", "127.0.0.1"))
    ap.add_argument("--port", type=int, default=int(env("BCD_PORT", "3306")))
    ap.add_argument("--user", default=env("BCD_USER", "becommerce"))
    ap.add_argument("--password", default=env("BCD_PASSWORD", "becommerce-local-only"))
    ap.add_argument("--orders", type=int, default=orders, help="적재할 주문 수")
    ap.add_argument("--start-date", type=date.fromisoformat, default=date(2026, 11, 2), help="첫 영업일(KST)")
    ap.add_argument("--days", type=int, default=7)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--reset", action="store_true", help="적재 전에 원본 표를 비운다")
    ap.add_argument("--expect-buffer-pool", type=int, default=int(env("BCD_EXPECT_BUFFER_POOL", "0")),
                    help="바이트. 서버 값이 다르면 실행하지 않는다. 0이면 보지 않는다")
    ap.add_argument("--out", type=Path, help="결과 폴더. 기본은 실험 폴더의 results/<UTC 시각>")
    return ap


def connect(args, autocommit=True):
    return pymysql.connect(host=args.host, port=args.port, user=args.user, password=args.password,
                           database="becommerce", autocommit=autocommit)


def sql(folder, name):
    return (Path(folder) / name).read_text(encoding="utf-8")


def query(conn, statement, params=None):
    with conn.cursor() as cur:
        cur.execute(statement, params)
        return cur.fetchall()


def scalar(conn, statement, params=None):
    value = query(conn, statement, params)[0][0]
    return int(value) if isinstance(value, Decimal) else value


def reset_tables(conn):
    """원본 표를 비운다. 플랫폼 판매자(id 1)는 남긴다. 계정에 DROP 권한이 있어야 한다."""
    with conn.cursor() as cur:
        cur.execute("SET FOREIGN_KEY_CHECKS=0")
        for table in TABLES:
            cur.execute(f"TRUNCATE TABLE {table}")
        cur.execute("DELETE FROM sellers WHERE id > 1")
        cur.execute("SET FOREIGN_KEY_CHECKS=1")
    conn.commit()


def virtual_run(args):
    """적재를 준비한다. 돌려준 객체의 advance(until) 로 진행한다."""
    options = loadgen.build_parser().parse_args([])
    options.seed = args.seed
    conn = connect(args, autocommit=False)
    if args.reset:
        reset_tables(conn)
    return loadgen.VirtualRun(conn, options, args.orders, args.start_date, args.days)


def load_all(args, report):
    run = virtual_run(args)
    started = time.monotonic()
    run.advance()
    run.conn.close()
    report.data["load"] = {"seconds": round(time.monotonic() - started, 1), **run.counts}
    return run


def check_generated(conn):
    """결과를 쓰기 전에 센다. 하나라도 0이면 무효."""
    counts = {
        "승인": scalar(conn, "SELECT COUNT(*) FROM internal_records WHERE seq = 0"),
        "취소": scalar(conn, "SELECT COUNT(*) FROM internal_records WHERE seq > 0"),
        "결과 모름": scalar(conn, "SELECT COUNT(*) FROM payment_history WHERE to_status = 'UNKNOWN'"),
        "날짜를 넘긴 취소": scalar(conn, "SELECT COUNT(*) FROM internal_records c"
                                   " JOIN internal_records a ON a.order_no = c.order_no AND a.seq = 0"
                                   " WHERE c.seq > 0 AND c.trade_date > a.trade_date"),
    }
    require_nonzero(counts)
    return counts


def require_nonzero(counts):
    empty = [name for name, n in counts.items() if not n]
    if empty:
        raise Unmet(f"0건이라 무효: {', '.join(empty)}")


def percentile(values, p):
    """가장 가까운 순위 방식."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p * len(ordered) / 100) - 1)]


def latency_summary(values):
    """p95 는 표본 59개, p99 는 299개 이상일 때만 낸다(docs/measurement-rules.md)."""
    n = len(values)
    return {"n": n,
            "p50": round(percentile(values, 50), 2) if n else None,
            "p95": round(percentile(values, 95), 2) if n >= 59 else None,
            "p99": round(percentile(values, 99), 2) if n >= 299 else None,
            "max": round(max(values), 2) if n else None}


def environment(conn, args):
    cpu = platform.processor() or platform.machine()
    try:
        for line in open("/proc/cpuinfo", encoding="utf-8"):
            if line.startswith("model name"):
                cpu = line.split(":", 1)[1].strip()
                break
    except OSError:
        pass
    commit = os.environ.get("BCD_COMMIT")
    if not commit:
        commit = subprocess.run(["git", "-C", str(DATA), "rev-parse", "HEAD"],
                                capture_output=True, text=True).stdout.strip() or "알 수 없음"
        if subprocess.run(["git", "-C", str(DATA), "status", "--porcelain", "--", "."],
                          capture_output=True, text=True).stdout.strip():
            commit += " (커밋하지 않은 변경 있음)"
    pool = scalar(conn, "SELECT @@innodb_buffer_pool_size")
    if args.expect_buffer_pool and pool != args.expect_buffer_pool:
        raise RuntimeError(f"버퍼 풀 크기가 다르다: 서버 {pool}, 기대 {args.expect_buffer_pool}")
    return {"장비": "GitHub Actions" if os.environ.get("GITHUB_ACTIONS") else "로컬",
            "OS": platform.platform(), "CPU": cpu, "논리 CPU": os.cpu_count(),
            "메모리_GiB": round(os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / 2**30, 1),
            "MySQL": scalar(conn, "SELECT VERSION()"),
            "innodb_buffer_pool_size": pool, "커밋": commit,
            "실행 시각(UTC)": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}


def dataset_size(conn):
    with conn.cursor() as cur:
        cur.execute("SET SESSION information_schema_stats_expiry = 0")
        cur.execute("ANALYZE TABLE orders, order_items, payments, payment_history, internal_records, settlement_items")
        cur.fetchall()
    rows = query(conn, "SELECT table_name, data_length + index_length FROM information_schema.tables"
                       " WHERE table_schema = 'becommerce'")
    return {"데이터와 색인 바이트": int(sum(r[1] or 0 for r in rows)),
            "주문 행": scalar(conn, "SELECT COUNT(*) FROM orders")}


def md_table(headers, rows):
    def cell(v):
        return "없음" if v is None else str(v)
    lines = ["| " + " | ".join(headers) + " |", "|" + "---|" * len(headers)]
    lines += ["| " + " | ".join(cell(v) for v in row) + " |" for row in rows]
    return "\n".join(lines)


class Report:
    def __init__(self, title, out):
        self.title, self.out = title, out
        self.data, self.sections = {}, []

    def add(self, heading, body):
        self.sections.append((heading, body))

    def write(self):
        self.out.mkdir(parents=True, exist_ok=True)
        (self.out / "result.json").write_text(
            json.dumps(self.data, ensure_ascii=False, indent=2, default=_json_value) + "\n", encoding="utf-8")
        head = [f"# {self.title}", "", f"- 상태: {self.data.get('상태')}"]
        if self.data.get("사유"):
            head.append(f"- 사유: {self.data['사유']}")
        body = [f"\n## {h}\n\n{b}" for h, b in self.sections]
        for key, label in (("환경", "환경"), ("조건 확인", "조건 확인"), ("데이터", "데이터 크기"), ("load", "적재")):
            if key in self.data:
                body.append(f"\n## {label}\n\n" + md_table(["항목", "값"], self.data[key].items()))
        (self.out / "result.md").write_text("\n".join(head + body) + "\n", encoding="utf-8")


def _json_value(v):
    if isinstance(v, Decimal):
        return int(v) if v == v.to_integral_value() else float(v)
    return str(v)


def run_experiment(title, folder, args, body):
    """body(args, report) 를 돌리고 결과 파일을 남긴 뒤 종료 코드를 돌려준다."""
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    report = Report(title, args.out or Path(folder) / "results" / stamp)
    report.data["인자"] = {k: str(v) for k, v in vars(args).items() if k not in ("password", "out")}
    try:
        body(args, report)
        report.data["상태"], code = "판정함", EXIT_OK
    except Unmet as e:
        report.data["상태"], report.data["사유"], code = "무효", str(e), EXIT_UNMET
    except Exception as e:  # 결과 폴더에 실패 사유를 남기고 0이 아닌 코드로 끝낸다
        traceback.print_exc()
        report.data["상태"], report.data["사유"], code = "실행 오류", f"{type(e).__name__}: {e}", EXIT_ERROR
    report.write()
    print((report.out / "result.md").read_text(encoding="utf-8"))
    print(f"결과: {report.out}", file=sys.stderr)
    return code
