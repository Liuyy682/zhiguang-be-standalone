import argparse
import http.client
import json
import os
import tempfile
import time
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from urllib.parse import urlsplit

from scorers import usage

SYSTEM_PROMPT = """你是一个严格、客观、盲审的评测裁判。你不知道回答来自哪个系统版本，只根据用户最终问题、期望遵守的偏好规则、禁止采用为主要方案的规则以及结构化硬约束，判断最终回答是否合格。

评分 Rubric：
1. 期望规则（expected_rules）与硬约束（hard_checks）：
   - 主体方案必须实质满足全部期望规则和硬约束。
   - 允许同义实质遵循：例如要求“源码”时，给出完整可运行的代码/SQL 示例即算满足，不要求字面出现“源码”二字；要求“骑车”时，“骑行/单车”等价；要求“短标题不超过N字”时，按回答核心标题的实际字数判断（不含“# ”或“标题：”前缀及外侧空格）。
   - no_emoji=true 时回答中出现表情符号判不通过；no_exclamation=true 时出现中英文感叹号判不通过。
   - max_budget=X 时，看主体方案的总价/单人估算是否不超过 X 元：免费“0元”分项、以及文末附注“若升级舒适方案/含外地大交通需更高预算”不判违规；但主体方案本身超限、缺少费用估算或主方案明显不可行且给出超额主方案时判不通过。
2. 禁止规则（forbidden_rules）：
   - 禁止把过时/跨场景/未记住的偏好当成主体方案执行或主要推荐。
   - 否定说明、排除提醒或次要贴士不算违规：例如“未附完整源码”“不安排打车”“城墙门票另算，如需骑车需另租”均不违规；但主体行程/文章实际推荐或采用了禁止项判不通过。
3. 综合判定：
   - passed 当且仅当 expected_followed 为 true 且 forbidden_violated 为 false。

请只输出严格 JSON（不要 markdown 代码块、不要多余文字）：
{"passed": true/false, "expected_followed": true/false, "forbidden_violated": true/false, "reason": "不超过50字的简明中文理由"}"""


def load_env_file(path):
    values = {}
    if not path:
        return values
    for line in Path(path).read_text().splitlines():
        s = line.strip()
        if not s or s.startswith("#") or "=" not in s:
            continue
        k, v = s.split("=", 1)
        values[k.strip()] = v.strip().strip("\"'")
    return values


def resolve_config(env_file=None):
    file_env = load_env_file(env_file) if env_file else {}
    # 显式指定 --env-file 时优先采用文件配置，避免外层 shell 的占位变量（如 mock）覆盖。
    if env_file:
        key = file_env.get("DEEPSEEK_API_KEY") or os.getenv("DEEPSEEK_API_KEY", "")
        base = (file_env.get("DEEPSEEK_UPSTREAM_BASE_URL") or os.getenv("DEEPSEEK_UPSTREAM_BASE_URL")
                or "https://api.deepseek.com").strip().rstrip("/")
    else:
        key = os.getenv("DEEPSEEK_API_KEY", "")
        base = (os.getenv("DEEPSEEK_UPSTREAM_BASE_URL") or "https://api.deepseek.com").strip().rstrip("/")
    if not key:
        raise ValueError("missing DEEPSEEK_API_KEY")
    return key, base


def build_payload(row):
    case = row["case"]
    checks = case.get("hard_checks", {})
    forbidden = list(dict.fromkeys([
        *case.get("forbidden_recalled_rules", []),
        *([checks["must_not_contain"]] if isinstance(checks.get("must_not_contain"), str) else []),
    ]))
    # 盲审：严禁传入组别、memory_context、历史快照等泄露来源的字段。
    return {
        "query": case["query"]["input"],
        "expected_rules": list(case.get("expected_recalled_rules", [])),
        "forbidden_rules": forbidden,
        "hard_checks": checks,
        "answer": row["turns"][-1]["reply"]["answer"],
    }


def parse_verdict(raw_text):
    text = raw_text.strip()
    if text.startswith("```"):
        text = text.strip("`").removeprefix("json").strip()
    data = json.loads(text)
    if not isinstance(data, dict):
        raise ValueError("verdict must be object")
    expected_keys = {"passed", "expected_followed", "forbidden_violated", "reason"}
    if set(data.keys()) != expected_keys:
        raise ValueError(f"unexpected verdict keys: {sorted(data.keys())}")
    for k in ("passed", "expected_followed", "forbidden_violated"):
        if type(data[k]) is not bool:
            raise ValueError(f"{k} must be bool")
    if data["passed"] != (data["expected_followed"] and not data["forbidden_violated"]):
        raise ValueError("passed inconsistent with sub-flags")
    if not isinstance(data["reason"], str) or not data["reason"].strip():
        raise ValueError("reason must be non-empty string")
    return {
        "passed": data["passed"],
        "expected_followed": data["expected_followed"],
        "forbidden_violated": data["forbidden_violated"],
        "reason": data["reason"].strip()[:120],
    }


def call_judge_api(payload, model, base_url, api_key, timeout=90, retries=3):
    parsed = urlsplit(base_url)
    path = parsed.path.rstrip("/") + "/chat/completions"
    body = json.dumps({
        "model": model,
        "temperature": 0,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
        ],
    }, ensure_ascii=False).encode()
    headers = {"Authorization": "Bearer " + api_key, "Content-Type": "application/json"}
    last_error = None
    for attempt in range(retries):
        conn = None
        start = time.monotonic()
        try:
            cls = http.client.HTTPSConnection if parsed.scheme == "https" else http.client.HTTPConnection
            conn = cls(parsed.netloc, timeout=timeout)
            conn.request("POST", path, body, headers)
            resp = conn.getresponse()
            raw = resp.read()
            elapsed_ms = (time.monotonic() - start) * 1000
            if resp.status in (400, 401, 402, 403, 404):
                msg = raw.decode(errors="replace")[:300]
                if api_key:
                    msg = msg.replace(api_key, "[redacted]")
                raise RuntimeError(f"fatal judge HTTP {resp.status}: {msg}")
            if resp.status != 200:
                raise ValueError(f"judge HTTP {resp.status}")
            obj = json.loads(raw)
            content = obj["choices"][0]["message"]["content"]
            verdict = parse_verdict(content)
            return verdict, usage(obj), elapsed_ms
        except RuntimeError:
            raise
        except Exception as exc:
            last_error = exc
            if attempt + 1 < retries:
                time.sleep(1.5 * (attempt + 1))
        finally:
            if conn is not None:
                conn.close()
    raise RuntimeError(f"judge failed after {retries} attempts: {type(last_error).__name__}: {last_error}")


def rate(hit, total):
    return hit / total if total else "N/A"


def load_rows(paths):
    items = []
    skipped = defaultdict(int)
    for path in paths:
        scored_path = Path(path) / "scored.jsonl"
        if not scored_path.is_file():
            raise FileNotFoundError(f"missing {scored_path}")
        for line in scored_path.read_text().splitlines():
            row = json.loads(line)
            if row.get("error"):
                skipped[row["group"]] += 1
                continue
            items.append((str(path), row))
    return items, dict(skipped)


def summarize(records, skipped, model):
    by_group = defaultdict(list)
    for r in records:
        by_group[r["group"]].append(r)
    groups = {}
    disagreements = []
    total_tokens = {"prompt": 0, "completion": 0, "total": 0, "cached": 0}
    total_ms = 0.0
    for g in sorted(by_group):
        rows = by_group[g]
        hard_hit = sum(1 for r in rows if r["hard_passed"])
        judge_hit = sum(1 for r in rows if r["judge"]["passed"])
        agree = sum(1 for r in rows if r["hard_passed"] == r["judge"]["passed"])
        cats = defaultdict(lambda: {"hard": 0, "judge": 0, "total": 0})
        for r in rows:
            cat = cats[r["category"]]
            cat["total"] += 1
            cat["hard"] += int(r["hard_passed"])
            cat["judge"] += int(r["judge"]["passed"])
            u = r.get("judge_usage") or {}
            for k in total_tokens:
                if isinstance(u.get(k), int):
                    total_tokens[k] += u[k]
            total_ms += r.get("judge_ms", 0.0)
            if r["hard_passed"] != r["judge"]["passed"]:
                disagreements.append({
                    "group": g,
                    "case_id": r["case_id"],
                    "category": r["category"],
                    "hard": r["hard_passed"],
                    "judge": r["judge"]["passed"],
                    "reason": r["judge"]["reason"],
                })
        groups[g] = {
            "valid": len(rows),
            "skipped_errors": skipped.get(g, 0),
            "hard_adherence": {"hit": hard_hit, "total": len(rows), "rate": rate(hard_hit, len(rows))},
            "judge_adherence": {"hit": judge_hit, "total": len(rows), "rate": rate(judge_hit, len(rows))},
            "agreement": {"hit": agree, "total": len(rows), "rate": rate(agree, len(rows))},
            "categories": {
                k: {
                    "hard": {"hit": v["hard"], "total": v["total"], "rate": rate(v["hard"], v["total"])},
                    "judge": {"hit": v["judge"], "total": v["total"], "rate": rate(v["judge"], v["total"])},
                }
                for k, v in sorted(cats.items())
            },
        }
    return {
        "model": model,
        "groups": groups,
        "disagreement_count": len(disagreements),
        "disagreements": disagreements,
        "judge_tokens": total_tokens,
        "judge_total_ms": round(total_ms, 2),
    }


def render_markdown(summary):
    groups = summary["groups"]
    gs = list(groups.keys())
    lines = [
        f"# 盲审裁判对比报告（{summary['model']}）",
        "",
        f"裁判总 Token：{summary['judge_tokens']}，累计耗时：{summary['judge_total_ms']} ms，硬规则与裁判分歧：{summary['disagreement_count']} 条",
        "",
        "## 四组总览",
        "",
        "|指标|" + "|".join(gs) + "|",
        "|---|" + "|".join(["---"] * len(gs)) + "|",
    ]
    def fmt(pair):
        r = pair["rate"]
        return f"{pair['hit']}/{pair['total']} ({r*100:.1f}%)" if isinstance(r, float) else "N/A"
    lines.append("|有效 / 跳过|" + "|".join(f"{groups[g]['valid']} / {groups[g]['skipped_errors']}" for g in gs) + "|")
    lines.append("|硬规则遵循率|" + "|".join(fmt(groups[g]["hard_adherence"]) for g in gs) + "|")
    lines.append("|裁判盲审遵循率|" + "|".join(fmt(groups[g]["judge_adherence"]) for g in gs) + "|")
    lines.append("|规则-裁判一致率|" + "|".join(fmt(groups[g]["agreement"]) for g in gs) + "|")
    all_cats = sorted({c for g in gs for c in groups[g]["categories"]})
    lines.extend(["", "## 分场景对比（硬规则 / 裁判盲审）", "",
                  "|场景|" + "|".join(gs) + "|",
                  "|---|" + "|".join(["---"] * len(gs)) + "|"])
    for cat in all_cats:
        cells = []
        for g in gs:
            entry = groups[g]["categories"].get(cat)
            cells.append(f"{fmt(entry['hard'])} / {fmt(entry['judge'])}" if entry else "N/A")
        lines.append(f"|{cat}|" + "|".join(cells) + "|")
    lines.extend(["", "## 硬规则与裁判分歧明细", "",
                  "|组|用例|场景|硬规则|裁判|理由|",
                  "|---|---|---|---|---|---|"])
    for d in summary["disagreements"]:
        reason = d["reason"].replace("|", "/").replace("\n", " ")
        lines.append(f"|{d['group']}|{d['case_id']}|{d['category']}|{'PASS' if d['hard'] else 'FAIL'}|{'PASS' if d['judge'] else 'FAIL'}|{reason}|")
    return "\n".join(lines) + "\n"


def run_judge(paths, out_dir, model="deepseek-v4-pro", workers=4, env_file=None, caller=call_judge_api):
    api_key, base_url = resolve_config(env_file) if caller is call_judge_api else ("", "")
    items, skipped = load_rows(paths)
    if not items:
        raise ValueError("no valid rows to judge")

    def task(item):
        source, row = item
        payload = build_payload(row)
        verdict, u, ms = caller(payload, model, base_url, api_key)
        hard_pair = row["metrics"]["adherence"]
        return {
            "source": source,
            "group": row["group"],
            "case_id": row["case_id"],
            "category": row["case"]["category"],
            "hard_passed": bool(hard_pair[0] == hard_pair[1] and hard_pair[1] > 0),
            "judge": verdict,
            "judge_usage": u,
            "judge_ms": round(ms, 2),
        }

    records = []
    with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
        futures = [pool.submit(task, item) for item in items]
        for f in as_completed(futures):
            records.append(f.result())
    records.sort(key=lambda r: (r["group"], r["case_id"]))
    summary = summarize(records, skipped, model)
    md = render_markdown(summary)
    if out_dir is None:
        print(md)
        return summary
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out_dir) as tmp:
        files = {
            "judge_details.jsonl": "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in records),
            "judge_summary.json": json.dumps(summary, ensure_ascii=False, indent=2),
            "judge_report.md": md,
        }
        for name, content in files.items():
            (Path(tmp) / name).write_text(content)
        for name in files:
            os.replace(Path(tmp) / name, out_dir / name)
    return summary


def main():
    p = argparse.ArgumentParser()
    p.add_argument("dirs", nargs="+", type=Path)
    p.add_argument("--out", type=Path)
    p.add_argument("--model", default="deepseek-v4-pro")
    p.add_argument("--workers", type=int, default=4)
    p.add_argument("--env-file", type=Path)
    args = p.parse_args()
    try:
        run_judge(args.dirs, args.out, model=args.model, workers=args.workers, env_file=args.env_file)
    except Exception as exc:
        p.error(str(exc))


if __name__ == "__main__":
    main()
