import json
import re
import unicodedata

from budget import within_budget


# 同一组规则用于提取、持久化、召回和回答，正向与禁止项使用同一判定。
ALIASES = {
    "骑车": r"骑车|骑行|骑(?:共享)?单车|(?:共享)?自行车|共享单车",
    "源码": r"源码|源代码",
    "打车": r"打车|叫车|网约车|出租车",
}
NEGATED = re.compile(
    r"(?:不(?:要|再|用|必|需|能|可|会)?|无需|没有|禁止|避免|别|取消|去掉|排除)"
    r"(?:建议|推荐|考虑|选择|使用|安排|包含|提供|展示|添加|写|用|坐|乘坐|采用|单独的|任何){0,4}$"
)
TITLE = re.compile(r"(?m)^[ \t]*(?:#[ \t]+(?:标题[ \t]*:[ \t]*)?|标题[ \t]*:[ \t]*)([^\n]+)")
TITLE_LIMIT = re.compile(r"用短标题不超过([一二三四五六七八九十\d]+)字")
CHINESE_DIGITS = str.maketrans("一二三四五六七八九", "123456789")
AMOUNT_RULE = re.compile(r"(预算不超过)?(\d+)(元|以内)")


def normalize(text):
    return unicodedata.normalize("NFKC", text).replace("**", "").replace("__", "")


def compact(text):
    return re.sub(r"""[ \t“”‘’"'「」]""", "", normalize(text))


def article_title(answer):
    text = normalize(answer).strip()
    title = TITLE.search(text)
    if title:
        return title[1].strip()
    # 无标记标题须独占首段，避免将普通正文或后续小节当成标题。
    first, _, rest = text.partition("\n")
    if rest.startswith("\n") and rest.strip() and not re.search(r"^[#>*-]|[。!?;]$", first):
        return first.strip()
    return ""


def mentioned(rule, text):
    """逐处判断，否定句不能抵消后文实际出现的推荐。"""
    text = compact(text)
    rule = compact(rule)
    if not rule:
        raise ValueError("空匹配规则")
    if rule in ("不用表情", "不用感叹号"):
        target = r"(?:表情(?:符号)?|emoji)" if rule == "不用表情" else "感叹号"
        return bool(re.search(r"(?:不(?:要|再)?(?:使用|用|加|添加)|禁止使用|避免使用)" + target, text, re.I))
    title = TITLE_LIMIT.fullmatch(rule)
    if title:
        limit = title[1].translate(CHINESE_DIGITS)
        length = rf"(?:不超过|最多|至多|限制在){limit}个?字|(?<![\d十]){limit}个?字以内"
        return any("标题" in clause and re.search(length, clause)
                   and not re.search(r"(?:取消|无需|不要求)(?:限制)?(?:短)?标题", clause)
                   for clause in re.split(r"[。;!?\n]", text.translate(CHINESE_DIGITS)))
    if rule == "包含交通和住宿":
        return mentioned("交通", text) and mentioned("住宿", text)
    amount = AMOUNT_RULE.fullmatch(rule)
    if amount:
        # 上限与实际金额分开匹配，避免将 1300 元、300 天等当成 300 元。
        number = r"(?<![\d.])(?<!\d,)" + amount[2] + r"(?:\.0+)?"
        if amount[1] or amount[3] == "以内":
            return bool(re.search(number + r"(?:元)?以内", text) or re.search(
                r"(?:预算上限|预算不超过|不超过|控制在|限额)(?:为|是|:)?"
                + number + r"元", text))
        return bool(re.search(number + "元", text))
    for match in re.finditer(ALIASES.get(rule, re.escape(rule)), text):
        if not NEGATED.search(text, max(0, match.start() - 20), match.start()):
            return True
    return False


def check(answer, checks):
    if not isinstance(answer,str) or len(re.findall(r"[\w\u4e00-\u9fff]",answer))<4:
        return False
    for name,value in checks.items():
        if name=="max_budget":
            if not within_budget(answer, value): return False
        elif name=="title_max_chars":
            title=article_title(answer)
            if not re.search(r"\w",title) or len(title)>value:
                return False
        elif name=="must_contain_all":
            if not isinstance(value,list) or not value or not all(isinstance(x,str) and x.strip() for x in value):
                raise ValueError(name)
            if not all(mentioned(x,answer) for x in value): return False
        elif name=="must_not_contain":
            if mentioned(value,answer): return False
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
    return any(mentioned(rule, x["content"]) for x in items)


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
