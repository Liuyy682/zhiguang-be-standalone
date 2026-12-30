import argparse
import hashlib
import json
import shutil
from collections import defaultdict
from pathlib import Path
from scorers import score,usage


TIMINGS=("sync_e2e_ms","first_llm_prepare_ms","post_persist_prepare_ms","extraction_wait_ms","llm_call_ms")
SCORING_FILES = ("scorers.py", "budget.py", "analyze.py")


def distribution(values):
    ordered=sorted(values)
    if not ordered:
        return dict.fromkeys(("mean","p50","p95"),"N/A")
    def percentile(q):
        index=(len(ordered)-1)*q
        left=int(index)
        right=min(left+1,len(ordered)-1)
        return ordered[left]+(ordered[right]-ordered[left])*(index-left)
    return dict(mean=sum(ordered)/len(ordered),p50=percentile(.5),p95=percentile(.95))


def rates(metrics):
    return {k:dict(hit=h,total=n,rate=h/n if n else "N/A") for k,(h,n) in metrics.items()}


def analyze(source, *, out=None):
    manifest=json.loads((source/"manifest.json").read_text())
    dest = source if out is None else out
    if out is not None:
        dest.mkdir(parents=True, exist_ok=False)
        shutil.copyfile(source/"details.jsonl", dest/"details.jsonl")
        manifest["rescored_from"] = str(source)
    # hashes 是采集时的指纹，离线重评单独标记实际使用的评分代码。
    manifest["scoring_hashes"] = {
        name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
        for name in SCORING_FILES
    }
    rows=[json.loads(line) for line in (dest/"details.jsonl").read_text().splitlines()]
    summary={}
    models=set()
    lines=["# 长期记忆评测",manifest["parameters"]["mode"]]
    for g in manifest["groups"]:
        group=[r for r in rows if r["group"]==g]
        metrics=defaultdict(lambda:[0,0])
        categories=defaultdict(lambda:defaultdict(lambda:[0,0]))
        costs=defaultdict(list)
        tokens=defaultdict(list)
        calls=missing=business=errors=0
        paired=[]
        for row in group:
            category=categories[row["case"]["category"]]
            jobs=[j for j in manifest.get("job_counts",[]) if j["user_id"]==row["user_id"]]
            expected=0 if g=="A" else len(row["case"]["turns"])+1
            if "job_counts" in manifest and (sum(j["n"] for j in jobs)!=expected or any(j["status"]!="COMPLETED" for j in jobs)):
                row.setdefault("error","final job audit")
            for t in row["turns"]:
                for k in TIMINGS[:-1]:
                    if t.get(k)!=None: costs[k].append(t[k])
                for e in t["events"]:
                    calls+=1
                    costs["llm_call_ms"].append(e["llm_call_ms"])
                    try:
                        response=json.loads(e.get("response","{}"))
                    except ValueError:
                        response={}
                    models.add(response.get("model") or e.get("model","unknown"))
                    u=usage(response)
                    missing+=u["prompt"] is None
                    for k,v in u.items():
                        if v is not None: tokens[k].append(v)
                    if None not in (u["prompt"],u["cached"]): paired.append(u)
            if not row.get("error"):
                try:
                    row.update(score(row))
                except (ValueError,KeyError,IndexError,TypeError) as exc:
                    row["error"]="schema "+str(exc)
            if row.get("error"):
                errors+=1
                continue
            costs["context_bytes"].extend(row["context_bytes"])
            failed=False
            for k,(hit,n) in row["metrics"].items():
                for bucket in (metrics,category):
                    bucket[k][0]+=hit
                    bucket[k][1]+=n
                failed |= bool(hit if k.endswith("forbidden") or k in ("query_pollution","false_rejection") else n-hit)
            business+=failed
        prompt=sum(u["prompt"] for u in paired)
        planned=manifest["planned"]//len(manifest["groups"])
        valid=len(group)-errors
        result=dict(valid=valid,engineering_failures=planned-valid,coverage=valid/planned,business_failures=business,
                    calls=calls,missing_usage=missing,cache_hit=sum(u["cached"] for u in paired)/prompt if prompt else "N/A",
                    tokens={k:sum(tokens[k]) if tokens[k] else "N/A" for k in ("prompt","completion","total","cached")},
                    means={k:sum(v)/len(v) for k,v in costs.items() if v},
                    timings={k:distribution(costs[k]) for k in TIMINGS},
                    categories={k:rates(v) for k,v in categories.items()},
                    metrics=rates(metrics))
        summary[g]=result
        lines.extend(["","## Group "+g,"","|指标|结果|","|---|---|"])
        for key,value in result.items():
            if key not in ("metrics","timings","categories"): lines.append(f"|{key}|{value}|")
        for k,v in result["metrics"].items():
            lines.append(f"|{k}|{v['rate']} ({v['hit']}/{v['total']})|")
        lines.extend(["","|耗时 (ms)|mean|p50|p95|","|---|---|---|---|"])
        for k,v in result["timings"].items():
            lines.append(f"|{k}|{v['mean']}|{v['p50']}|{v['p95']}|")
        lines.extend(["","|类别|指标|命中/总数|比例|","|---|---|---|---|"])
        for category,values in result["categories"].items():
            for k,v in values.items():
                lines.append(f"|{category}|{k}|{v['hit']}/{v['total']}|{v['rate']}|")
    manifest["models"]=sorted(models)
    manifest["engineering_errors"]=sum(x["engineering_failures"] for x in summary.values())
    manifest["window_errors"]=len(manifest["window"]["errors"])+manifest["window"]["pending"]
    lines.extend(["",f"窗口异常 {manifest['window_errors']}，工程失败实例 {manifest['engineering_errors']}"])
    for name,data in [("manifest",manifest),("summary",summary)]:
        (dest/(name+".json")).write_text(json.dumps(data,ensure_ascii=False,indent=2))
    (dest/"scored.jsonl").write_text("".join(json.dumps(r,ensure_ascii=False)+"\n" for r in rows))
    (dest/"report.md").write_text("\n".join(lines)+"\n")
    if manifest["engineering_errors"] or manifest["window_errors"]:
        raise SystemExit(1)

if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("--out", type=Path, help="离线重评到一个新目录，保留原批次")
    args = parser.parse_args()
    analyze(args.source, out=args.out)
