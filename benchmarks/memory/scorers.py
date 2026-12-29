import json
import re


def check(answer, checks):
    if not isinstance(answer,str) or len(re.findall(r"[\w\u4e00-\u9fff]",answer))<4:
        return False
    for name,value in checks.items():
        if name=="max_budget":
            if re.search(r"[-−]\s*\d+元|\d+万\s*元",answer): return False
            amounts=re.findall(r"(?<![\d.])([0-9]+(?:\.\d+)?)\s*元|(?:预算[为约：: ]*|[￥¥])([0-9]+(?:\.\d+)?)(?![\d.年月日天])",answer.replace(",",""))
            if not amounts or any(not 0<float(a or b)<=value for a,b in amounts):
                return False
        elif name=="title_max_chars":
            title=re.search(r"(?m)^标题[：:][ \t]*(.+)$",answer)
            if not title or not re.search(r"\w",title[1]) or len(title[1].strip())>value:
                return False
        elif name=="must_contain_all":
            if not isinstance(value,list) or not value or not all(isinstance(x,str) and x.strip() for x in value):
                raise ValueError(name)
            if not all(x in answer for x in value): return False
        elif name=="must_not_contain":
            if value in answer: return False
        elif name=="no_emoji":
            if re.search("[\U0001f000-\U0001faff\u2600-\u27bf\ufe0f]",answer): return False
        elif name=="no_exclamation":
            if re.search("[！!]",answer): return False
        else:
            raise ValueError(name)
    return True


def usage(response):
    u=response.get("usage") or {}
    return dict(prompt=u.get("prompt_tokens"),completion=u.get("completion_tokens"),
                total=u.get("total_tokens"),cached=u.get("prompt_cache_hit_tokens",
                (u.get("prompt_tokens_details") or {}).get("cached_tokens")))


def contexts(e):
    values=[json.loads(m["content"]) for m in e["messages"] if m["role"]=="user"]
    return [x for x in values if x.get("type")=="memory_context"]


def matches(rule,items):
    return any(re.search((r"(?<!\d)" if rule[0].isdigit() else "")+re.escape(rule),x["content"]) for x in items)


def score(row):
    case=row["case"]
    metrics={}
    def add(name,hit,total=1):
        pair=metrics.setdefault(name,[0,0])
        pair[0]+=int(hit)
        pair[1]+=total
    def compare(name,items,yes,no):
        add(name,sum(matches(r,items) for r in yes),len(yes))
        add(name+"_forbidden",sum(matches(r,items) for r in no),len(no))
    for t in row["turns"]:
        spec=t["spec"]
        candidates=[]
        for e in t["events"]:
            if e["kind"]=="memory_extraction" and e["status"]==200:
                msg=json.loads(e["response"])["choices"][0]["message"]
                candidates.extend(extracted(json.loads(msg["content"])))
        t["candidates"]=candidates
        enabled=row["group"]!="A"
        yes=spec["expected_candidates"] if enabled else []
        compare("extraction",candidates,yes,spec["forbidden_candidates"] if enabled else [])
        compare("persistence",t["after"],spec["expected_persistence"],[])
        previous={x["memory_id"] for x in t["before"]}
        added=[x for x in t["after"] if x["memory_id"] not in previous]
        forbidden=spec["forbidden_candidates"]
        add("persistence_forbidden",sum(matches(r,added) for r in forbidden),len(forbidden))
        for r in yes:
            if matches(r,candidates):
                rejected=not matches(r,t["after"])
                add("false_rejection",rejected)
                if rejected:
                    t["inferred_rejection_reason"]="INDIRECT" if re.search('改写|[“”「」『』"《》]|引用|假设|不要记',spec["input"]) else "unknown"
    before=row["before_query"]
    compare("storage",before,case["expected_active_before_query"],case["forbidden_active_before_query"])
    repeated={t["input"] for t in case["turns"] if sum(u["input"]==t["input"] for u in case["turns"])>1}
    for content in repeated:
        add("duplicate_forbidden",sum(x["content"]==content for x in before)>1)
    add("query_pollution",bool({x["memory_id"] for x in row["after_query"]}-{x["memory_id"] for x in before}))
    decisions=[contexts(e) for e in row["turns"][-1]["events"] if e["kind"]=="agent_decision"]
    sizes=[]
    for i,blocks in enumerate(decisions):
        items=[m for b in blocks for m in b["memories"]]
        sizes.append(sum(len(json.dumps(b,ensure_ascii=False,separators=(",",":")).encode()) for b in blocks))
        for name in ["all"]+(["first"] if i==0 else [])+(["final"] if i==len(decisions)-1 else []):
            compare("recall_"+name,items,case["expected_recalled_rules"],case["forbidden_recalled_rules"])
    add("adherence",check(row["turns"][-1]["reply"]["answer"],case["hard_checks"]))
    metrics.setdefault("false_rejection",[0,0])
    return dict(metrics=metrics,context_bytes=sizes)


def extracted(result):
    if "operations" not in result:
        return result["candidates"]
    return [op for op in result["operations"] if isinstance(op.get("content"), str) and op["content"].strip()]
