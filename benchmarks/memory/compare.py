import argparse
import hashlib
import json
import os
import re
import tempfile
from collections import Counter
from decimal import Decimal
from pathlib import Path

from analyze import SCORING_FILES, TIMINGS, distribution
from scorers import usage

VERSION = "1.0"
ROOT = Path(__file__).resolve().parent
CASES = ROOT / "cases/memory_eval.jsonl"
HASHES = (".runtime/app.jar", ".runtime/schema.sql", "cases/memory_eval.jsonl", "scorers.py", "proxy.py")
PROTOCOL = dict(B="candidates", C="operations", D="operations_scene")
NA = "N/A"
SHORT = "INSUFFICIENT_DATA"
PENDING = "PENDING_REAL_RUN"
SCENE = "adherence storage storage_forbidden recall_final recall_final_forbidden false_rejection".split()
CORE = ("adherence extraction extraction_forbidden persistence persistence_forbidden false_rejection "
        "storage storage_forbidden duplicate_forbidden query_pollution recall_first recall_first_forbidden "
        "recall_final recall_final_forbidden recall_all recall_all_forbidden").split()


def check(condition, message):
    if not condition:
        raise ValueError(message)


def nonempty(s):
    return isinstance(s, str) and s.strip()


def natural(n):
    return type(n) is int and n >= 0


def parse(text):
    def unique(pairs):
        obj = dict(pairs)
        check(len(obj) == len(pairs), "duplicate JSON key")
        return obj

    def invalid(value):
        raise ValueError(f"invalid JSON number {value}")

    return json.loads(text, object_pairs_hook=unique, parse_constant=invalid)


def rows(path):
    for i, line in enumerate(path.read_text().splitlines(), 1):
        try:
            row = parse(line)
        except ValueError as error:
            raise ValueError(f"{path}:{i} {error}") from error
        check(isinstance(row, dict) and nonempty(row.get("case_id")), f"{path}:{i} case_id")
        yield row


def groups(names):
    check(isinstance(names, list) and names and len(set(names)) == len(names)
          and set(names) <= set("ABCD"), f"invalid or duplicate groups {names}")
    return set(names)


def baseline(m, clean):
    mode = m["parameters"]["mode"]
    check(mode in ("mock", "real"), "mode")
    check(nonempty(m["git"]), "git")
    check(type(m["dirty"]) is bool and not (clean and m["dirty"]), "dirty")
    hashes = {}
    for key in HASHES:
        value = m["hashes"].get(key)
        check(isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value), f"hashes {key}")
        hashes[key] = value
    result = dict(mode=mode, judge=m["parameters"]["judge"], git=m["git"], dirty=m["dirty"], hashes=hashes)
    # 历史批次只有采集时的 scorers.py 指纹，禁止与新口径混合汇总。
    scoring = m.get("scoring_hashes")
    if "scoring_hashes" in m:
        check(isinstance(scoring, dict) and set(scoring) == set(SCORING_FILES)
              and all(isinstance(v, str) and re.fullmatch("[0-9a-f]{64}", v)
                      for v in scoring.values()), "scoring_hashes")
    result["scoring_hashes"] = scoring
    if mode == "mock":
        check(nonempty(m["mock_version"]), "mock_version")
        result["mock_version"] = m["mock_version"]
    else:
        models = m["models"]
        check(isinstance(models, list) and models and all(map(nonempty, models)), "models")
        result["models"] = sorted(set(models))
    return result


def cache_stats(records):
    events = [e for r in records for t in r["turns"] for e in t["events"]]
    decisions = [e for e in events if e["kind"] == "agent_decision"]
    result = dict(all_calls=len(events), decision_calls=len(decisions),
                  extraction_calls=sum(e["kind"] == "memory_extraction" for e in events))
    for prefix, calls in [("", events), ("decision_", decisions)]:
        valid = prompt = cached = 0
        for event in calls:
            try:
                response = json.loads(event.get("response", "{}"))
            except ValueError:  # Failed upstream calls still count towards coverage.
                continue
            u = usage(response)
            if natural(u["prompt"]) and natural(u["cached"]):
                valid += 1
                prompt += u["prompt"]
                cached += u["cached"]
        result[prefix+"cache_valid_calls"] = valid
        result[prefix+"cache_coverage"] = valid / len(calls) if calls else NA
        result[prefix+"cache_hit"] = cached / prompt if prompt else NA
    return result


def index(path, names):
    data = {g: {} for g in names}
    for row in rows(path):
        g, cid = row["group"], row["case_id"]
        check(g in names and cid not in data[g] and not row.get("error"), f"{path} invalid {g}/{cid}")
        data[g][cid] = row
    return data


def read_batch(path, clean, suite):
    m = parse((path/"manifest.json").read_text())
    summary = parse((path/"summary.json").read_text())
    base = baseline(m, clean)
    names = groups(m["groups"])
    check(names == summary.keys(), "summary groups")
    check(m["observed_protocols"] == {g: PROTOCOL[g] for g in names - {"A"}}, "observed_protocols")
    for key in ("engineering_errors", "window_errors"):
        check(natural(m[key]) and m[key] == 0, key)
    details = index(path/"details.jsonl", names)
    scored_path = path/"scored.jsonl"
    scored = index(scored_path, names) if suite or scored_path.exists() else None
    ids = set(details[m["groups"][0]])
    check(ids and natural(m["planned"]) and m["planned"] == len(ids)*len(names), "planned")
    for g, s in summary.items():
        check(details[g].keys() == ids, f"{g} details case_id")
        check(natural(s["valid"]) and s["valid"] == len(ids) and natural(s["engineering_failures"])
              and s["engineering_failures"] == 0 and type(s["coverage"]) in (int, float)
              and s["coverage"] == 1, f"{g} valid/engineering_failures/coverage")
        for metrics in [s["metrics"], *s["categories"].values()]:
            for key, item in metrics.items():
                hit, total = item["hit"], item["total"]
                check(natural(hit) and natural(total) and hit <= total, f"{g} {key} hit/total")
                if not total:
                    item["rate"] = NA
        if suite:
            check(ids == suite.keys(), f"{g} full suite case_id")
            for cid, row in details[g].items():
                if "case" in row:
                    check(row["case"]["category"] == suite[cid], f"{cid} category")
            check(s["categories"].keys() == set(suite.values()), f"{g} categories")
        if scored:
            check(scored[g].keys() == ids, f"{g} scored case_id")
            values = []
            for cid, row in scored[g].items():
                v = row["context_bytes"]
                check(isinstance(v, list) and v and all(map(natural, v)), f"{g}/{cid} context_bytes")
                values.extend(v)
            context = dict(distribution(values), max=max(values))
        else:
            context = dict(mean=s["means"].get("context_bytes", NA), p50=NA, p95=NA, max=NA)
        s.update(source=str(path), observed_protocol=PROTOCOL.get(g, NA), planned=len(ids),
                 engineering_errors=0, window_errors=0, context_bytes=context, **cache_stats(details[g].values()))
        check(s["calls"] == s["all_calls"], f"{g} calls mismatch")
    return base, summary, ids


def rate(metrics, key):
    item = metrics.get(key)
    return item["rate"] if item and item["total"] else NA


def diff(x, y):
    if type(x) not in (int, float) or type(y) not in (int, float):
        return NA
    return float(Decimal(str(x)) - Decimal(str(y)))


def evaluate(data, mock):
    a, d = data.get("A", {}), data.get("D", {})
    metrics = d.get("metrics", {})
    categories = d.get("categories", {})
    size = d.get("context_bytes", {}).get("p95", NA)

    def status(*checks):
        if any(value == NA or value is None for value, _ in checks):
            return SHORT
        return "TRIGGERED" if any(test(value) for value, test in checks) else "OK"

    def quality(*checks):
        return PENDING if mock else status(*checks)

    def prepare(s):
        return s.get("timings", {}).get("first_llm_prepare_ms", {}).get("p95")

    follow = categories.get("ambiguous_followup", {})
    scene = categories.get("scene_isolation_override", {})
    conflicts = [rate(categories.get(k, {}), "storage_forbidden")
                 for k in ("preference_update", "preference_reversal")]
    conflicts.append(rate(metrics, "false_rejection"))
    cache_delta = NA
    if all(s.get("decision_cache_coverage") == 1 for s in (a, d)):
        cache_delta = diff(d["decision_cache_hit"], a["decision_cache_hit"])
    volume = (size, lambda x: x > 2048)
    result = {
        "es_vector_hybrid_recall": {
            "offline_quality": quality((rate(follow, "recall_final"), lambda x: x < .85),
                                       (rate(follow, "adherence"), lambda x: x < .85)),
            "online_scale": "PENDING_ONLINE_DATA",
        },
        "scene_expansion_or_llm_classifier": quality(
            (rate(scene, "recall_final"), lambda x: x < .90),
            (rate(scene, "recall_final_forbidden"), lambda x: x > .05)),
        "conflict_extraction_upgrade": quality(*[(v, lambda x: x > .05) for v in conflicts]),
        "l3_persona_or_context_compression": {
            "context_bytes_p95": status(volume),
            "prompt_cache_regression": quality((cache_delta, lambda x: x < -.10)),
        },
        "sync_prepare_latency_budget": status((diff(prepare(d), prepare(a)), lambda x: x > 80)),
    }
    if mock:
        negative = ("storage_forbidden", "recall_final_forbidden", "false_rejection",
                    "duplicate_forbidden", "query_pollution")
        result["mock_health"] = status(volume, (d.get("business_failures"), bool),
                                       (rate(metrics, "adherence"), lambda x: x != 1),
                                       *[(rate(metrics, k), bool) for k in negative])
    return result


def core(s):
    return dict(business_failures=s["business_failures"], **{k: rate(s["metrics"], k) for k in CORE})


def stats(group, name):
    if name == "context_bytes":
        return group[name]
    return group.get("timings", {}).get(name, {})


def fields(name):
    return ["mean", "p50", "p95"] + (["max"] if name == "context_bytes" else [])


def compare(paths, required=None, full=False, clean=False, cases_file=CASES):
    suite = None
    if full:
        cases = list(rows(cases_file))
        suite = {r["case_id"]: r["category"] for r in cases}
        check(len(cases) == len(suite) == 30 and sorted(Counter(suite.values()).values()) == [5]*6
              and all(map(nonempty, suite.values())), "expected 30 unique cases, 6 categories x 5")
    data = {}
    base = None
    for path in paths:
        try:
            current, batch, ids = read_batch(path, clean, suite)
        except (KeyError, TypeError, AttributeError, ValueError) as error:
            raise ValueError(f"{path}: {error}") from error
        if base is None:
            base, expected = current, ids
        for k, v in base.items():
            check(current.get(k) == v, f"{path} inconsistent {k}")
        check(ids == expected, f"{path} inconsistent case_id")
        check(not data.keys() & batch.keys(), f"{path} duplicate groups")
        data.update(batch)
    check(data, "no input")
    if required is not None:
        check(groups(required.split(",")) == data.keys(), "require-groups mismatch")
    data = dict(sorted(data.items()))
    scripts = {f: hashlib.sha256((ROOT/f).read_bytes()).hexdigest()
               for f in ("eval.py", "analyze.py", "common.py", "compare.py")}
    deltas = {}
    for x, y in ("CB", "DC", "DA"):
        if x in data and y in data:
            left, right = core(data[x]), core(data[y])
            delta = {k: diff(v, right[k]) for k, v in left.items()}
            if x+y == "DA":
                for name in (*TIMINGS, "context_bytes"):
                    l, r = stats(data[x], name), stats(data[y], name)
                    delta[name] = {k: diff(l.get(k), r.get(k)) for k in fields(name)}
            deltas[f"Δ({x}-{y})"] = delta
    return dict(base, compare_version=VERSION, script_hashes=scripts, groups=data, deltas=deltas,
                triggers=evaluate(data, base["mode"] == "mock"),
                note="本机延迟仅供参考。初始工程阈值，5 例/类小样本触发后优先进入失败样本复核与扩充评测集。")


def markdown(report):
    data, deltas = report["groups"], report["deltas"]
    lines = ["# 长期记忆消融对比", ""]

    def block(obj):
        lines.extend(["```json", json.dumps(obj, ensure_ascii=False, indent=2), "```", ""])

    def table(title, columns, records):
        lines.extend(["## "+title, "", "|指标|"+"|".join(columns)+"|", "|---"*(len(columns)+1)+"|"])
        for key, cells in records:
            lines.append("|"+key+"|"+"|".join(str(round(x, 6)) if type(x) is float else str(x)
                                             for x in cells)+"|")
        lines.append("")

    def ratio(metrics, key):
        item = metrics.get(key, dict(hit=0, total=0))
        return f"{item['hit']}/{item['total']} ({rate(metrics, key)})"

    block({k: v for k, v in report.items() if k not in ("groups", "deltas", "triggers")})
    audit = "source observed_protocol valid planned engineering_errors window_errors".split()
    table("批次审计", data, [(k, [s[k] for s in data.values()]) for k in audit])
    records = []
    for k in ["business_failures", *CORE]:
        values = [s[k] if k == "business_failures" else ratio(s["metrics"], k) for s in data.values()]
        records.append((k, values+[d[k] for d in deltas.values()]))
    table("核心指标", [*data, *deltas], records)
    for cat in sorted(set().union(*(s["categories"] for s in data.values()))):
        table(cat, data, [(k, [ratio(s["categories"].get(cat, {}), k) for s in data.values()]) for k in SCENE])
    records = []
    da = "Δ(D-A)"
    for name in (*TIMINGS, "context_bytes"):
        for k in fields(name):
            cells = [stats(s, name).get(k, NA) for s in data.values()]
            records.append((name+"."+k, cells+([deltas[da][name][k]] if da in deltas else [])))
    table("耗时（ms）与查询轮每次模型决策注入的 memory_context JSON 字节数",
          [*data]+([da] if da in deltas else []), records)
    call_fields = ("calls all_calls decision_calls extraction_calls missing_usage cache_valid_calls cache_coverage "
              "decision_cache_valid_calls decision_cache_coverage tokens cache_hit decision_cache_hit").split()
    table("调用与缓存", data, [(k, [s[k] for s in data.values()]) for k in call_fields])
    lines.extend(["## 演进触发器", "", report["note"], ""])
    block(report["triggers"])
    return "\n".join(lines)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("dirs", nargs="+", type=Path)
    p.add_argument("--out", type=Path)
    p.add_argument("--require-groups")
    p.add_argument("--require-full-suite", action="store_true")
    p.add_argument("--require-clean", action="store_true")
    p.add_argument("--cases-file", type=Path, default=CASES)
    args = p.parse_args()
    try:
        result = compare(args.dirs, args.require_groups, args.require_full_suite, args.require_clean, args.cases_file)
        md = markdown(result)
        raw = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False)
        if args.out is None:
            print(md)
            return
        args.out.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=args.out) as tmp:
            files = {"comparison.md": md, "comparison.json": raw}
            for name, content in files.items():
                (Path(tmp)/name).write_text(content)
            for name in files:
                os.replace(Path(tmp)/name, args.out/name)
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
        p.error(str(error))


if __name__ == "__main__":
    main()
