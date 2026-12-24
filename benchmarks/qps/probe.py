"""Probe all 9 core online endpoints for functional & E2E correctness."""
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

BASE = "http://app:8080"
TOKENS = json.loads(Path("/runtime/tokens.json").read_text(encoding="utf-8"))
TOKEN_1 = TOKENS[0]
POST_ID = "1000000000000099999"


def http_req(method: str, path: str, token: str | None = None, body: dict | None = None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(f"{BASE}{path}", data=data, method=method)
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {raw[:400]}") from e


def main():
    # 1. Feed
    status, data = http_req("GET", "/api/v1/knowposts/feed?page=1&size=20")
    assert status == 200 and data and len(data["items"]) == 20, f"feed failed: {status} {data}"
    assert data["items"][0]["id"] == "1000000000000099999", f"feed first id mismatch: {data['items'][0]['id']}"
    assert data["items"][-1]["id"] == "1000000000000099980", f"feed last id mismatch: {data['items'][-1]['id']}"
    print("[OK] 1. GET /api/v1/knowposts/feed")

    # 2. Detail
    status, data = http_req("GET", f"/api/v1/knowposts/detail/{POST_ID}", token=TOKEN_1)
    assert status == 200 and data["id"] == POST_ID and data.get("title"), f"detail failed: {data}"
    print("[OK] 2. GET /api/v1/knowposts/detail/{id}")

    # 3. Counter
    status, data = http_req("GET", f"/api/v1/counter/knowpost/{POST_ID}?metrics=like,fav", token=TOKEN_1)
    assert status == 200 and "like" in data["counts"] and "fav" in data["counts"], f"counter failed: {data}"
    base_like = int(data["counts"]["like"])
    print(f"[OK] 3. GET /api/v1/counter/knowpost/{{id}} (initial like={base_like})")

    # 4. Like + Kafka -> Redis SDS end-to-end check
    status, data = http_req(
        "POST",
        "/api/v1/action/like",
        token=TOKEN_1,
        body={"entityType": "knowpost", "entityId": POST_ID},
    )
    assert status == 200 and data.get("changed") is True and data.get("liked") is True, f"like failed: {data}"
    folded = False
    for _ in range(15):
        time.sleep(0.5)
        _, cdata = http_req("GET", f"/api/v1/counter/knowpost/{POST_ID}?metrics=like,fav", token=TOKEN_1)
        if int(cdata["counts"]["like"]) >= base_like + 1:
            folded = True
            print(f"[OK] 4. POST /api/v1/action/like -> Kafka -> SDS folded (like={cdata['counts']['like']})")
            break
    if not folded:
        raise RuntimeError(f"like event was not folded into SDS within 7.5s (base_like={base_like})")

    # 5. Search
    status, data = http_req("GET", "/api/v1/search?q=Java&size=20", token=TOKEN_1)
    assert status == 200 and len(data.get("items", [])) > 0, f"search failed: {data}"
    print(f"[OK] 5. GET /api/v1/search (items={len(data['items'])})")

    # 6. Suggest
    status, data = http_req("GET", "/api/v1/search/suggest?prefix=Java&size=10", token=TOKEN_1)
    assert status == 200 and len(data.get("items", [])) > 0, f"suggest failed: {data}"
    print(f"[OK] 6. GET /api/v1/search/suggest (items={len(data['items'])})")

    # 7. Following
    status, data = http_req("GET", "/api/v1/relation/following?userId=1&limit=20&offset=0", token=TOKEN_1)
    assert status == 200 and isinstance(data, list) and len(data) == 20, f"following failed: len={len(data) if isinstance(data, list) else type(data)}"
    print("[OK] 7. GET /api/v1/relation/following (len=20)")

    # 8. Follow
    status, data = http_req("POST", "/api/v1/relation/follow?toUserId=600", token=TOKEN_1)
    assert status == 200 and data is True, f"follow failed: {status} {data}"
    print("[OK] 8. POST /api/v1/relation/follow")

    # 9. Auth Me
    status, data = http_req("GET", "/api/v1/auth/me", token=TOKEN_1)
    assert status == 200 and int(data["id"]) == 1, f"me failed: {data}"
    print("[OK] 9. GET /api/v1/auth/me")

    print("ALL 9 CORE ENDPOINTS PROBE PASSED")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"PROBE FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
