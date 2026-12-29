import http.client
import json
import os
import re
import threading
import select
import socket
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

VERSION = "2.2"


def classify(messages):
    for m in messages:
        if m["role"] == "system":
            for prefix, kind in [("仅从用户本人", "memory_extraction"), ("将历史摘要", "conversation_summary"), ("你是知光助手", "agent_decision")]:
                if m["content"].strip().startswith(prefix):
                    return kind
    return "unknown"


def users(messages):
    return [json.loads(m["content"]) for m in messages if m["role"] == "user"]


def scene_for(text, topic, key, existing):
    travel_scope = "旅游攻略|旅行攻略|旅行指南|出游攻略|旅游指南"
    tech_scope = "技术文章|技术解析|技术博客|架构文章|代码解析"
    travel = re.search(travel_scope + "|旅游|旅行|出游|两日游|三日游|一日游|行程安排|行程规划|景点|景区|西湖|古城|老街|民宿|自驾游", text)
    tech = re.search(tech_scope + "|线程池|分布式锁|缓存|消息队列|数据库|垃圾回收|网络协议|微服务|并发|索引|容器|Redis|MySQL|JVM|架构|排序", text, re.I)
    if re.search("所有内容|全部内容|所有文章|全部文章|任何内容|通用|全局|不限场景", text) or travel and tech:
        return "GLOBAL"
    if travel:
        return "TRAVEL_GUIDE"
    if tech:
        return "TECH_ARTICLE"
    if re.search("写文案|写帖子|写笔记|发帖子|写作风格|草稿", text):
        return "GENERAL_CREATION"
    if topic in ("TRAVEL_GUIDE", "TECH_ARTICLE", "GENERAL_CREATION"):
        return topic
    if key and key != "REQUIRED_SECTION":
        scenes = {m["sceneKey"] for m in existing if m["memoryKey"] == key}
        if len(scenes) > 1:
            return None
        if scenes:
            return scenes.pop()
    return "GLOBAL"


def mock(messages):
    kind = classify(messages)
    data = users(messages)
    if kind == "memory_extraction":
        payload = data[-1]
        texts = payload if isinstance(payload, list) else [turn["text"] for turn in payload["inputs"]]
        items = [dict(category="USER_PREFERENCE", content=s, evidence=s)
                 for s in texts if re.search("以后|我一直|我今后", s)
                 and not re.search("这次|这篇|假如|朋友说|不要记|假设", s)]
        if isinstance(payload, list):
            answer = json.dumps(dict(candidates=items[:5]), ensure_ascii=False)
        else:
            existing = payload["existingMemories"]
            rules = [("预算|控制在", "BUDGET_LIMIT"), ("骑车|地铁|步行|打车", "TRANSPORT_MODE"),
                     ("源码|案例", "CONTENT_STYLE"), ("标题", "TITLE_STYLE"), ("感叹号", "TONE_STYLE"),
                     ("表情", "EMOJI_STYLE"), ("交通和住宿", "REQUIRED_SECTION")]
            scenes = any("sceneKey" in m["content"] for m in messages if m["role"] == "system")
            operations = []
            for item in items:
                text = item["content"]
                key = next((k for pattern, k in rules if re.search(pattern, text)), None)
                if key and key not in ("BUDGET_LIMIT", "TRANSPORT_MODE"):
                    item["category"] = "CREATION_PREFERENCE"
                candidates = existing
                if scenes:
                    scene = scene_for(text, payload.get("topicScene"), key, existing)
                    if scene is None:
                        continue
                    item["sceneKey"] = scene
                    candidates = [m for m in existing if m["sceneKey"] == scene]
                target = next((m for m in candidates if m["content"] == text), None)
                action = "SKIP" if target else "ADD"
                if not target and key and key != "REQUIRED_SECTION":
                    target = next((m for m in candidates if m["memoryKey"] == key), None)
                    if target:
                        action = "SUPERSEDE"
                item.update(action=action, memoryKey=key, targetRef=target["ref"] if target else None)
                operations.append(item)
            answer = json.dumps(dict(operations=operations[:5]), ensure_ascii=False)
    elif kind == "conversation_summary":
        answer = json.dumps(dict.fromkeys("userGoals constraints completedItems openQuestions confirmedPosts feedbackReports".split(), []))
    elif kind == "agent_decision":
        q = [x["content"] for x in data if x.get("type") == "user_request"][-1]
        prefs = [m["content"] for x in data if x.get("type") == "memory_context" for m in x["memories"]]
        p = " ".join(prefs)
        amounts = re.findall(r"[0-9]+(?=元|以内)", p)
        tech = bool(re.search("技术文章|Redis|缓存|线程|索引|并发|数据库", q))
        topic = "技术解析" if tech else "旅行指南"
        answer = "标题：" + (topic if "短标题" in p else "从入门到实践的" + topic)
        answer += "\n" + ("问题分析" if tech else "行程安排")
        answer += "".join("\n" + word for word in ("交通","住宿","案例","源码","步行","骑车","地铁","打车") if word in p)
        if amounts or not tech:
            answer += "\n预算" + "或".join(n+"元" for n in amounts or ["900"])
        answer += "".join(x for x in ("骑车","地铁") if x in p)
        answer += "逛公园" if "公园" in q else "逛老街"
        answer += "，预算" + "或".join(amounts or ["900元"])
        answer += "" if "不用感叹号" in p else "！"
        answer += "" if "不用表情" in p else "😊"
    else:
        raise ValueError("unknown")
    return dict(id="chatcmpl-test", object="chat.completion", created=int(time.time()), model="mock",
                choices=[dict(index=0, finish_reason="stop", message=dict(role="assistant", content=answer))])


def forward(body, base, key, model, timeout):
    url = urlsplit(base)
    path = url.path.rstrip("/")
    conn = (http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection)(url.netloc, timeout=timeout)
    try:
        if model.strip():
            body["model"] = model
        conn.request("POST", path + "/chat/completions", json.dumps(body),
                     {"Authorization":"Bearer "+key, "Content-Type":"application/json"})
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


class Window:
    def __init__(self):
        self.lock = threading.Lock()
        self.owner = None
        self.pending = 0
        self.events = []
        self.errors = []
        self.orphans = []
        self.seen = set()

    def control(self, path, arg):
        with self.lock:
            if path == "/clock":
                return dict(mode=os.getenv("MODE","mock"),utc=time.time(), errors=self.errors.copy(),orphans=self.orphans.copy(), pending=self.pending)
            if path == "/open" and self.owner is None and not self.pending and arg.get("run_id") and arg["run_id"] not in self.seen:
                self.seen.add(arg["run_id"])
                self.owner = arg
                self.events = []
                return {}
            if path == "/close" and self.owner == arg and self.owner and not self.pending:
                self.owner = None
                return dict(events=self.events, errors=self.errors.copy())
            self.errors.append(path)
            raise ValueError()

    def begin(self):
        with self.lock:
            self.pending += 1
            if not self.owner or self.pending > 1:
                self.errors.append("ambiguous")
            return self.owner

    def finish(self, event):
        with self.lock:
            if not self.owner or self.owner != event["owner"]:
                self.errors.append("late")
                self.orphans.append(event)
            self.events.append(event)
            self.pending -= 1


window = Window()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def body(self):
        if "chunked" not in self.headers.get("Transfer-Encoding", "").lower():
            return json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        data = bytearray()
        while True:
            size = int(self.rfile.readline().split(b";")[0], 16)
            if not size:
                self.rfile.readline()
                return json.loads(data)
            data.extend(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError()

    def reply(self, status, raw):
        self.send_response(status)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        self.connection.settimeout(60)
        path = urlsplit(self.path).path
        if path not in ("/chat/completions","/v1/chat/completions"):
            try:
                self.reply(200, json.dumps(window.control(path,self.body())).encode())
            except ValueError:
                self.reply(409,b"{}")
            return
        event = dict(utc=time.time(), owner=window.begin(), kind="unknown")
        start = time.monotonic()
        key = os.getenv("DEEPSEEK_API_KEY","")
        try:
            try:
                body = self.body()
                messages = body["messages"]
                event.update(kind=classify(messages), messages=messages)
                if os.getenv("MODE") == "real":
                    status, raw = forward(body, os.getenv("DEEPSEEK_UPSTREAM_BASE_URL") or os.getenv("UPSTREAM") or "https://api.deepseek.com/v1", key,
                                          os.getenv("DEEPSEEK_UPSTREAM_MODEL",""), 45)
                else:
                    status, raw = 200, json.dumps(mock(messages)).encode()
                event.update(model=body["model"], response=raw.decode(errors="replace"))
            except Exception as exc:
                event["error"] = type(exc).__name__
                status, raw = 504 if isinstance(exc,TimeoutError) else 502,b"{}"
            event.update(status=status,llm_call_ms=(time.monotonic()-start)*1000)
            if select.select([self.connection],[],[],0)[0] and not self.connection.recv(1,socket.MSG_PEEK):
                event["cancelled_or_late"]=True
            self.reply(status,raw)
        except OSError:
            event["cancelled_or_late"] = True
        finally:
            record = json.dumps(event)
            record = re.sub(r"(?i)Bearer [a-z0-9._~+/=-]+","Bearer [redacted]",record)
            for secret in (key,self.headers.get("Authorization","").split(" ")[-1]):
                if secret and secret != "mock":
                    record = record.replace(secret,"[redacted]")
            window.finish(json.loads(record))


if __name__ == "__main__":
    ThreadingHTTPServer((os.getenv("BIND",""),int(os.getenv("PORT",8000))),Handler).serve_forever()
