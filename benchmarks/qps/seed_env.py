"""Initialize Elasticsearch index mapping and bulk-load 100,000 deterministic docs."""
from datetime import datetime, timedelta, timezone
import json
import sys
import urllib.error
import urllib.request

ES_URL = "http://elasticsearch:9200"
INDEX = "zhiguang_content_index"
TOTAL_DOCS = 100_000
BATCH_SIZE = 2_000

TOPICS = [
    "Java", "Spring Boot", "Redis", "MySQL",
    "Kafka", "Elasticsearch", "Docker", "Kubernetes",
    "高并发", "分布式锁", "缓存一致性", "JVM调优",
    "索引优化", "微服务", "向量检索", "分片位图",
]
ASPECTS = [
    "架构设计", "性能压测", "最佳实践", "源码剖析", "生产复盘",
    "原理详解", "避坑指南", "调优实战", "容量规划", "高可用",
]
USER_TAGS = ["Java", "Redis", "MySQL", "Kafka", "Elasticsearch", "微服务", "云原生", "JVM"]
BASE_EPOCH_MS = int(datetime(2025, 1, 1, 0, 0, 0, tzinfo=timezone.utc).timestamp() * 1000)


def es_req(method: str, path: str, body: bytes | None = None, content_type: str = "application/json"):
    req = urllib.request.Request(f"{ES_URL}{path}", data=body, method=method)
    req.add_header("Content-Type", content_type)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"ES {method} {path} failed HTTP {e.code}: {raw[:500]}") from e


def ensure_index():
    try:
        es_req("GET", f"/{INDEX}")
        exists = True
    except RuntimeError as e:
        if "HTTP 404" in str(e):
            exists = False
        else:
            raise

    if exists:
        _, count_resp = es_req("GET", f"/{INDEX}/_count")
        cnt = int(count_resp.get("count", 0))
        if cnt == TOTAL_DOCS:
            print(f"ES index {INDEX} already has {cnt} docs, verifying ik analyzer...")
            check_ik()
            return
        print(f"ES index {INDEX} has {cnt} docs (expected {TOTAL_DOCS}), recreating...")
        es_req("DELETE", f"/{INDEX}")

    mapping = {
        "settings": {
            "number_of_shards": 1,
            "number_of_replicas": 0,
            "refresh_interval": "30s",
        },
        "mappings": {
            "properties": {
                "content_id": {"type": "long"},
                "content_type": {"type": "keyword"},
                "description": {"type": "text", "analyzer": "ik_max_word"},
                "title": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart"},
                "body": {"type": "text", "analyzer": "ik_max_word"},
                "tags": {"type": "keyword"},
                "author_id": {"type": "long"},
                "author_avatar": {"type": "keyword"},
                "author_nickname": {"type": "keyword"},
                "author_tag_json": {"type": "keyword"},
                "publish_time": {"type": "date"},
                "like_count": {"type": "integer"},
                "favorite_count": {"type": "integer"},
                "view_count": {"type": "integer"},
                "status": {"type": "keyword"},
                "img_urls": {"type": "keyword"},
                "is_top": {"type": "keyword"},
                "title_suggest": {"type": "completion"},
            }
        },
    }
    es_req("PUT", f"/{INDEX}", json.dumps(mapping).encode("utf-8"))
    print(f"Created ES index {INDEX} with IK mapping")
    check_ik()


def check_ik():
    body = json.dumps({"analyzer": "ik_max_word", "text": "Spring Boot 高并发缓存一致性调优实战"}).encode("utf-8")
    _, res = es_req("POST", f"/{INDEX}/_analyze", body)
    tokens = [t["token"] for t in res.get("tokens", [])]
    if not tokens:
        raise RuntimeError("IK analyzer returned empty tokens")
    print(f"IK analyzer ok, sample tokens: {tokens[:10]}")


def bulk_load():
    _, count_resp = es_req("GET", f"/{INDEX}/_count")
    if int(count_resp.get("count", 0)) == TOTAL_DOCS:
        return

    for start in range(0, TOTAL_DOCS, BATCH_SIZE):
        end = min(start + BATCH_SIZE, TOTAL_DOCS)
        lines = []
        for n in range(start, end):
            pid = 1_000_000_000_000_000_000 + n
            uid = (n % 2000) + 1
            topic = TOPICS[n % 16]
            aspect = ASPECTS[(n // 16) % 10]
            title = f"{topic} {aspect} 第{n:05d}篇"
            desc = f"围绕{topic}开展{aspect}，记录核心指标与落地经验"[:45]
            body = (
                f"{title}。本文系统探讨{topic}在{aspect}场景下的关键方案，"
                f"覆盖容量评估、热点治理、索引与缓存策略以及异常恢复机制。"
            )
            author_tag = USER_TAGS[uid % 8]
            doc = {
                "content_id": pid,
                "content_type": "image_text",
                "title": title,
                "description": desc,
                "body": body,
                "tags": [topic, aspect],
                "author_id": uid,
                "author_avatar": f"https://images.bench.invalid/avatars/{uid}.png",
                "author_nickname": f"压测用户{uid:04d}",
                "author_tag_json": json.dumps([author_tag], ensure_ascii=False),
                "publish_time": BASE_EPOCH_MS + n * 1000,
                "like_count": (n * 7) % 500,
                "favorite_count": (n * 3) % 200,
                "view_count": (n * 19) % 5000,
                "status": "published",
                "img_urls": [f"https://images.bench.invalid/covers/{(n % 20) + 1}.png"],
                "is_top": "0",
                "title_suggest": title,
            }
            lines.append(json.dumps({"index": {"_index": INDEX, "_id": str(pid)}}, separators=(",", ":")))
            lines.append(json.dumps(doc, ensure_ascii=False, separators=(",", ":")))
        payload = ("\n".join(lines) + "\n").encode("utf-8")
        _, resp = es_req("POST", "/_bulk", payload, content_type="application/x-ndjson")
        if resp.get("errors"):
            errs = [item for item in resp.get("items", []) if item.get("index", {}).get("error")]
            raise RuntimeError(f"Bulk insert had errors in batch {start}..{end}: {errs[:3]}")
        if end % 20_000 == 0 or end == TOTAL_DOCS:
            print(f"Bulk indexed {end}/{TOTAL_DOCS} docs")

    es_req("PUT", f"/{INDEX}/_settings", json.dumps({"index": {"refresh_interval": "1s"}}).encode("utf-8"))
    es_req("POST", f"/{INDEX}/_refresh")
    _, count_resp = es_req("GET", f"/{INDEX}/_count")
    final_cnt = int(count_resp.get("count", 0))
    if final_cnt != TOTAL_DOCS:
        raise RuntimeError(f"Expected {TOTAL_DOCS} ES docs, got {final_cnt}")
    print(f"ES index {INDEX} ready with {final_cnt} docs")


if __name__ == "__main__":
    ensure_index()
    bulk_load()
