"""Orchestrate isolated Docker Compose QPS benchmarks for all 9 core endpoints + mixed traffic."""
from datetime import datetime, timezone
from pathlib import Path
import json
import os
import re
import subprocess
import sys
import threading
import time

os.chdir(Path(__file__).resolve().parent)
RESULTS = Path("results")
RESULTS.mkdir(exist_ok=True)

# (mode, start_rate, max_rate, is_write_dirty, confirm_sec_strict)
ENDPOINTS = [
    ("feed",      200, 4000, False, 45),
    ("detail",    100, 4000, False, 45),
    ("counter",   200, 4000, False, 45),
    ("me",        200, 4000, False, 45),
    ("following", 200, 4000, False, 45),
    ("suggest",   100, 3000, False, 45),
    ("search",     50, 2000, False, 45),
    ("like",      100, 3000, True,  45),
    ("follow",     50, 2000, True,  45),
    ("mixed",     100, 2000, True, 120),
]

ACTIVE_SDS_START = 95000
ACTIVE_SDS_END = 99999  # 5,000 active posts


def ts():
    return datetime.now(timezone.utc).strftime("%H:%M:%S")


def compose(*args, output=False, check=True):
    return subprocess.run(
        ["docker", "compose", *args],
        check=check,
        text=True,
        stdout=subprocess.PIPE if output else None,
    )


def redis(*args):
    return compose(
        "exec", "-T", "redis",
        "redis-cli", "--no-auth-warning", "-a", "bench",
        *args,
        output=True,
    ).stdout.strip()


def mysql_exec(sql: str):
    return compose(
        "exec", "-T", "mysql",
        "mysql", "-h127.0.0.1", "-ubench", "-pbench", "bench", "-N", "-e", sql,
        output=True,
    ).stdout.strip()


def init_redis_sds():
    # Initialize only 5,000 active post SDS zero counters to keep Redis keyspace small
    # (CounterAggregationConsumer.flush() runs KEYS agg:v1:* every 1s).
    lua = f"""
        local z = string.rep(string.char(0), 20)
        for i={ACTIVE_SDS_START},{ACTIVE_SDS_END} do
            redis.call('SET', 'cnt:v1:knowpost:10000000000000' .. i, z)
        end
        return redis.call('DBSIZE')
    """
    dbsize = redis("EVAL", lua, "0")
    print(f"[{ts()}] Redis initialized with {dbsize} keys (5,000 active SDS)", flush=True)


def reset_between_tests(clean_mysql: bool = False):
    # Remove bitmaps, aggregation buckets, rate limiters, backoff keys, locks; keep/restore SDS
    lua = """
        local deleted = 0
        for _, pat in ipairs({'bm:*', 'agg:*', 'rl:*', 'backoff:*', 'lock:*'}) do
            local ks = redis.call('KEYS', pat)
            for i=1,#ks,500 do
                local batch = {}
                for j=i,math.min(i+499,#ks) do
                    table.insert(batch, ks[j])
                end
                if #batch > 0 then
                    deleted = deleted + redis.call('UNLINK', unpack(batch))
                end
            end
        end
        return deleted
    """
    deleted = redis("EVAL", lua, "0")
    init_redis_sds()
    if clean_mysql:
        mysql_exec("DELETE FROM following WHERE to_user_id >= 541; TRUNCATE TABLE outbox;")
    print(f"[{ts()}] State reset (unlinked {deleted} temp redis keys, clean_mysql={clean_mysql})", flush=True)


def ensure_kafka_topics():
    for topic, parts in [("counter-events", "4"), ("canal-outbox", "1")]:
        compose(
            "exec", "-T", "kafka",
            "/opt/kafka/bin/kafka-topics.sh",
            "--bootstrap-server", "localhost:9092",
            "--create", "--if-not-exists",
            "--topic", topic,
            "--partitions", parts,
            "--replication-factor", "1",
        )
    print(f"[{ts()}] Kafka topics ensured", flush=True)


def check_kafka_lag() -> dict:
    # Poll briefly to allow counter-agg to drain recent writes
    lag_info = {"total_lag": -1, "raw": ""}
    for attempt in range(10):
        res = compose(
            "exec", "-T", "kafka",
            "/opt/kafka/bin/kafka-consumer-groups.sh",
            "--bootstrap-server", "localhost:9092",
            "--describe", "--group", "counter-agg",
            output=True, check=False,
        )
        raw = res.stdout or ""
        total_lag = 0
        found = False
        for line in raw.splitlines():
            parts = line.split()
            if len(parts) >= 6 and parts[1] == "counter-events" and parts[5].isdigit():
                total_lag += int(parts[5])
                found = True
        lag_info = {"total_lag": total_lag if found else 0, "raw": raw.strip(), "attempts": attempt + 1}
        if found and total_lag == 0:
            break
        if attempt < 9:
            time.sleep(1.0)
    return lag_info


def wait_app_healthy(timeout_s: int = 120):
    deadline = time.time() + timeout_s
    health_ok = False
    while time.time() < deadline:
        res = compose(
            "run", "--rm", "-T", "tools",
            "python", "-c",
            "import urllib.request; r=urllib.request.urlopen('http://app:8080/actuator/health', timeout=3); print(r.read().decode())",
            output=True, check=False,
        )
        if res.returncode == 0 and '"UP"' in (res.stdout or ""):
            health_ok = True
            print(f"[{ts()}] App is UP, waiting for Kafka consumer group counter-agg...", flush=True)
            break
        time.sleep(2)
    if not health_ok:
        compose("logs", "--tail", "80", "app", check=False)
        sys.exit("App failed to become healthy within timeout")
    while time.time() < deadline:
        cg = compose(
            "exec", "-T", "kafka",
            "/opt/kafka/bin/kafka-consumer-groups.sh",
            "--bootstrap-server", "localhost:9092",
            "--describe", "--group", "counter-agg",
            output=True, check=False,
        )
        if "counter-events" in (cg.stdout or "") and "consumer-counter-agg" in (cg.stdout or ""):
            print(f"[{ts()}] Kafka consumer group counter-agg is assigned and ready", flush=True)
            return
        time.sleep(1)
    compose("logs", "--tail", "80", "app", check=False)
    sys.exit("Kafka consumer group counter-agg failed to join within timeout")


def verify_mysql_seed():
    counts = mysql_exec(
        "SELECT (SELECT COUNT(*) FROM users), "
        "(SELECT COUNT(*) FROM know_posts), "
        "(SELECT COUNT(*) FROM following);"
    )
    print(f"[{ts()}] MySQL counts (users, know_posts, following): {counts}", flush=True)
    parts = counts.split()
    if parts != ["2000", "100000", "20000"]:
        mysql_exec("DELETE FROM following WHERE to_user_id >= 541; TRUNCATE TABLE outbox;")
        counts = mysql_exec(
            "SELECT (SELECT COUNT(*) FROM users), "
            "(SELECT COUNT(*) FROM know_posts), "
            "(SELECT COUNT(*) FROM following);"
        )
        parts = counts.split()
        if parts != ["2000", "100000", "20000"]:
            sys.exit(f"Unexpected MySQL seed counts: {counts}")


def start_infra():
    print(f"[{ts()}] Starting mysql, redis, kafka, elasticsearch...", flush=True)
    compose("up", "-d", "--wait", "mysql", "redis", "kafka", "elasticsearch")
    verify_mysql_seed()
    ensure_kafka_topics()
    compose("run", "--rm", "-T", "tools", "python", "seed_env.py")
    reset_between_tests(clean_mysql=True)
    print(f"[{ts()}] Starting app (2 CPU / 2 GiB)...", flush=True)
    compose("up", "-d", "--force-recreate", "app")
    wait_app_healthy()


def run_probe():
    print(f"[{ts()}] Running functional & E2E probe on all 9 core endpoints...", flush=True)
    compose("run", "--rm", "-T", "tools", "python", "probe.py")
    lag = check_kafka_lag()
    print(f"[{ts()}] Probe Kafka lag check: {lag['total_lag']}", flush=True)
    reset_between_tests(clean_mysql=True)


class StatsSampler:
    def __init__(self):
        self.stop_event = threading.Event()
        self.samples = []
        self.thread = threading.Thread(target=self._loop, daemon=True)

    def _loop(self):
        cid = compose("ps", "-q", "app", output=True, check=False).stdout.strip()
        if not cid:
            return
        while not self.stop_event.is_set():
            try:
                st = subprocess.run(
                    ["docker", "stats", "--no-stream", "--format", "{{.CPUPerc}}|{{.MemUsage}}", cid],
                    text=True, stdout=subprocess.PIPE, check=False,
                )
                line = (st.stdout or "").strip()
                if "|" in line:
                    cpu_s, mem_s = line.split("|", 1)
                    cpu_val = float(cpu_s.replace("%", "").strip()) if "%" in cpu_s else None
                    self.samples.append({"t": time.time(), "cpu_pct": cpu_val, "mem": mem_s.strip()})
            except Exception:
                pass
            self.stop_event.wait(1.0)

    def start(self):
        self.thread.start()

    def stop(self) -> dict:
        self.stop_event.set()
        self.thread.join(timeout=5)
        cpus = [s["cpu_pct"] for s in self.samples if s.get("cpu_pct") is not None]
        mem_last = self.samples[-1]["mem"] if self.samples else None
        return {
            "count": len(self.samples),
            "cpu_avg_pct": round(sum(cpus) / len(cpus), 1) if cpus else None,
            "cpu_max_pct": round(max(cpus), 1) if cpus else None,
            "mem_last": mem_last,
            "samples": self.samples,
        }


def run_k6(run_name: str, mode: str, rate: int, duration: str, sample_stats: bool = False) -> dict:
    pre_vus = max(20, min(200, int(rate * 0.25)))
    max_vus = max(100, min(600, int(rate * 0.8)))
    sampler = StatsSampler() if sample_stats else None
    if sampler:
        sampler.start()
    try:
        compose(
            "run", "--rm", "-T",
            "-e", f"RUN={run_name}",
            "-e", f"MODE={mode}",
            "-e", f"RATE={rate}",
            "-e", f"DURATION={duration}",
            "-e", f"PRE_VUS={pre_vus}",
            "-e", f"MAX_VUS={max_vus}",
            "k6", "run", "-q", "--no-usage-report", "/load.js",
        )
    finally:
        stats = sampler.stop() if sampler else None

    summary_path = RESULTS / f"{run_name}.summary.json"
    data = json.loads(summary_path.read_text(encoding="utf-8"))
    if stats is not None:
        data["app_stats"] = {
            "cpu_avg_pct": stats["cpu_avg_pct"],
            "cpu_max_pct": stats["cpu_max_pct"],
            "mem_last": stats["mem_last"],
            "sample_count": stats["count"],
        }
        summary_path.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")
    return data


def eval_stage(data: dict, target_rate: int, p99_limit_ms: float) -> tuple[bool, str]:
    reasons = []
    if data["http_failed_count"] > 0:
        reasons.append(f"http_fail={data['http_failed_count']}")
    if data["biz_fail"] > 0:
        reasons.append(f"biz_fail={data['biz_fail']}")
    if data["dropped_iterations"] > 0:
        reasons.append(f"dropped={data['dropped_iterations']}")
    if data["achieved_rps"] < target_rate * 0.98:
        reasons.append(f"rps={data['achieved_rps']}<{target_rate*0.98:.1f}")
    p99 = data["latency_ms"]["p99"]
    if p99 is None or p99 >= p99_limit_ms:
        reasons.append(f"p99={p99:.1f}ms>={p99_limit_ms}" if p99 is not None else "p99=null")
    return (len(reasons) == 0), ("; ".join(reasons) if reasons else "OK")


def run_trial(mode: str, rate: int, is_write_dirty: bool, trial_idx: int) -> dict:
    if is_write_dirty:
        reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
    # 5s transition warmup + 25s steady measurement
    run_k6(f"{mode}-t{trial_idx}-{rate}-w", mode, rate, "5s", sample_stats=False)
    if is_write_dirty:
        # Clean after 5s warmup only for follow/like? Actually warmup consumes <5s*rate, well under 1M pairs;
        # reset keeps MySQL clean and avoids dup hits on follow.
        reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
    data = run_k6(f"{mode}-t{trial_idx}-{rate}", mode, rate, "25s", sample_stats=False)
    s_ok, s_why = eval_stage(data, rate, 100.0)
    r_ok, r_why = eval_stage(data, rate, 200.0)
    p95 = data["latency_ms"]["p95"]
    p99 = data["latency_ms"]["p99"]
    print(
        f"[{ts()}] {mode:10s} trial {rate:5d} rps -> actual={data['achieved_rps']:7.1f} "
        f"p95={p95:6.1f}ms p99={p99:6.1f}ms drop={data['dropped_iterations']} fail={data['biz_fail']+data['http_failed_count']} "
        f"| <100ms:{s_ok} ({s_why}) | <200ms:{r_ok}",
        flush=True,
    )
    data["strict_ok"] = s_ok
    data["relaxed_ok"] = r_ok
    time.sleep(2)
    return data


def binary_refine(mode: str, lo: int, hi: int, is_write_dirty: bool, p99_limit: float,
                  trials: list, trial_counter: list) -> int:
    # Up to 2 binary search steps to converge to ~10% resolution
    for _ in range(2):
        if hi - lo <= max(25, int(lo * 0.12)):
            break
        mid = int(((lo + hi) / 2) // 25) * 25
        if mid <= lo or mid >= hi:
            break
        trial_counter[0] += 1
        d = run_trial(mode, mid, is_write_dirty, trial_counter[0])
        trials.append(d)
        ok = d["strict_ok"] if p99_limit == 100.0 else d["relaxed_ok"]
        if ok:
            lo = mid
        else:
            hi = mid
    return lo


def benchmark_endpoint(mode: str, start_rate: int, max_rate: int, is_write_dirty: bool, confirm_sec: int):
    done_path = RESULTS / f"{mode}.done.json"
    if done_path.exists():
        print(f"[{ts()}] Skipping {mode} (already completed: {done_path})", flush=True)
        return

    print(f"\n[{ts()}] ===== Benchmarking {mode} (start={start_rate}, max={max_rate}, confirm={confirm_sec}s) =====", flush=True)
    # Initial 10s JVM / cache warmup
    reset_between_tests(clean_mysql=is_write_dirty)
    run_k6(f"{mode}-warmup", mode, min(start_rate, 200), "10s", sample_stats=False)
    if is_write_dirty:
        reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))

    trials = []
    trial_counter = [0]
    strict_lo, strict_hi = 0, None
    relaxed_lo, relaxed_hi = 0, None

    rate = start_rate
    while rate <= max_rate:
        trial_counter[0] += 1
        d = run_trial(mode, rate, is_write_dirty, trial_counter[0])
        trials.append(d)
        if d["strict_ok"]:
            strict_lo = rate
        elif strict_hi is None:
            strict_hi = rate

        if d["relaxed_ok"]:
            relaxed_lo = rate
        elif relaxed_hi is None:
            relaxed_hi = rate

        # Stop doubling once relaxed SLA fails OR severe overload occurs
        if not d["relaxed_ok"]:
            break
        if rate == max_rate:
            break
        next_rate = min(max_rate, rate * 2)
        if next_rate == rate:
            break
        rate = next_rate

    # Refine strict (<100ms) boundary
    if strict_lo > 0 and strict_hi is not None and strict_hi > strict_lo:
        strict_lo = binary_refine(mode, strict_lo, strict_hi, is_write_dirty, 100.0, trials, trial_counter)
    if strict_lo > relaxed_lo:
        relaxed_lo = strict_lo

    # Refine relaxed (<200ms) boundary if different from strict
    if relaxed_lo > strict_lo and relaxed_hi is not None and relaxed_hi > relaxed_lo:
        relaxed_lo = binary_refine(mode, relaxed_lo, relaxed_hi, is_write_dirty, 200.0, trials, trial_counter)

    # Steady-state confirmation at strict limit (if > 0)
    strict_confirm = None
    if strict_lo > 0:
        if is_write_dirty:
            reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
        print(f"[{ts()}] Confirming {mode} strict (<100ms) @ {strict_lo} rps for {confirm_sec}s...", flush=True)
        run_k6(f"{mode}-confirm-strict-w", mode, strict_lo, "5s", sample_stats=False)
        if is_write_dirty:
            reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
        strict_confirm = run_k6(f"{mode}-confirm-strict", mode, strict_lo, f"{confirm_sec}s", sample_stats=True)
        if mode in ("like", "mixed"):
            strict_confirm["kafka_lag"] = check_kafka_lag()
        s_ok, s_why = eval_stage(strict_confirm, strict_lo, 100.0)
        strict_confirm["confirmed_ok"] = s_ok
        strict_confirm["confirm_note"] = s_why
        print(
            f"[{ts()}] CONFIRMED strict {mode} @ {strict_lo} rps: actual={strict_confirm['achieved_rps']:.1f} "
            f"p50={strict_confirm['latency_ms']['p50']:.1f} p95={strict_confirm['latency_ms']['p95']:.1f} "
            f"p99={strict_confirm['latency_ms']['p99']:.1f}ms cpu_avg={strict_confirm['app_stats']['cpu_avg_pct']}% "
            f"ok={s_ok} ({s_why})",
            flush=True,
        )

    # Steady-state confirmation at relaxed limit (only if strictly higher than strict_lo)
    relaxed_confirm = None
    if relaxed_lo > strict_lo:
        rel_sec = 45
        if is_write_dirty:
            reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
        print(f"[{ts()}] Confirming {mode} relaxed (<200ms) @ {relaxed_lo} rps for {rel_sec}s...", flush=True)
        run_k6(f"{mode}-confirm-relaxed-w", mode, relaxed_lo, "5s", sample_stats=False)
        if is_write_dirty:
            reset_between_tests(clean_mysql=(mode in ("follow", "mixed")))
        relaxed_confirm = run_k6(f"{mode}-confirm-relaxed", mode, relaxed_lo, f"{rel_sec}s", sample_stats=True)
        if mode in ("like", "mixed"):
            relaxed_confirm["kafka_lag"] = check_kafka_lag()
        r_ok, r_why = eval_stage(relaxed_confirm, relaxed_lo, 200.0)
        relaxed_confirm["confirmed_ok"] = r_ok
        relaxed_confirm["confirm_note"] = r_why
        print(
            f"[{ts()}] CONFIRMED relaxed {mode} @ {relaxed_lo} rps: actual={relaxed_confirm['achieved_rps']:.1f} "
            f"p50={relaxed_confirm['latency_ms']['p50']:.1f} p95={relaxed_confirm['latency_ms']['p95']:.1f} "
            f"p99={relaxed_confirm['latency_ms']['p99']:.1f}ms cpu_avg={relaxed_confirm['app_stats']['cpu_avg_pct']}% "
            f"ok={r_ok} ({r_why})",
            flush=True,
        )

    record = {
        "mode": mode,
        "start_rate": start_rate,
        "max_rate": max_rate,
        "strict_max_rps": strict_lo,
        "relaxed_max_rps": relaxed_lo,
        "strict_confirm": strict_confirm,
        "relaxed_confirm": relaxed_confirm,
        "trials": [
            {
                "target_rate": t["target_rate"],
                "achieved_rps": t["achieved_rps"],
                "p50": t["latency_ms"]["p50"],
                "p95": t["latency_ms"]["p95"],
                "p99": t["latency_ms"]["p99"],
                "max": t["latency_ms"]["max"],
                "dropped": t["dropped_iterations"],
                "http_fail": t["http_failed_count"],
                "biz_fail": t["biz_fail"],
                "strict_ok": t["strict_ok"],
                "relaxed_ok": t["relaxed_ok"],
            }
            for t in trials
        ],
    }
    tmp = done_path.with_suffix(".tmp")
    tmp.write_text(json.dumps(record, indent=2, ensure_ascii=False), encoding="utf-8")
    tmp.replace(done_path)


def main():
    action = sys.argv[1] if len(sys.argv) > 1 else "probe"
    start_infra()
    run_probe()
    if action == "probe":
        return
    selected = ENDPOINTS if action == "all" else [e for e in ENDPOINTS if e[0] == action]
    if not selected:
        sys.exit(f"Unknown action: {action}")
    for mode, start_rate, max_rate, is_write_dirty, confirm_sec in selected:
        benchmark_endpoint(mode, start_rate, max_rate, is_write_dirty, confirm_sec)
    subprocess.run([sys.executable, "analyze.py"], check=True)


if __name__ == "__main__":
    main()
