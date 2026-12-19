#!/usr/bin/env python3
"""Threaded OpenAI/DeepSeek compatible HTTP mock for Agent benchmarks."""

from __future__ import annotations

import json
import os
import re
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse


LOCK = threading.Lock()
EVENTS: dict[str, list[dict]] = {}
COUNTS: dict[str, int] = {}
BLOCK_NEXT_REPORT: set[str] = set()
RECOVERY_BLOCKED: set[str] = set()


def response(content: str) -> bytes:
    return json.dumps({
        "id": "chatcmpl-mock", "object": "chat.completion", "created": int(time.time()),
        "model": "deepseek-flash", "choices": [{"index": 0,
        "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
    }, ensure_ascii=False).encode()


def messages_text(messages) -> str:
    return "\n".join(str(m.get("content", "")) for m in messages if isinstance(m, dict))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def send_json(self, data, status=200):
        body = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        parsed = urlparse(self.path)
        if parsed.path == "/posts/17/content.txt":
            body = "从北门出发。".encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/plain;charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if parsed.path != "/__mock/events":
            return self.send_json({"error": "not found"}, 404)
        user_id = parse_qs(parsed.query).get("id", [""])[0]
        with LOCK:
            self.send_json({"id": user_id, "count": COUNTS.get(user_id, 0),
                            "events": list(EVENTS.get(user_id, []))})

    def do_HEAD(self):
        if urlparse(self.path).path != "/posts/17/content.txt":
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        body = "从北门出发。".encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain;charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()

    def read_json(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        chunks = []
        while True:
            size = int(self.rfile.readline().split(b";",1)[0],16)
            if not size:
                self.rfile.readline()
                return json.loads(b"".join(chunks))
            chunks.append(self.rfile.read(size))
            self.rfile.read(2)

    def do_POST(self):
        if self.path == "/__mock/block-next-report":
            data = self.read_json()
            user_id = str(data.get("id", ""))
            if not user_id:
                return self.send_json({"error": "id required"}, 400)
            with LOCK:
                BLOCK_NEXT_REPORT.add(user_id)
            return self.send_json({"ok": True, "id": user_id, "delay_seconds": 120})
        if urlparse(self.path).path not in ("/v1/chat/completions", "/chat/completions"):
            return self.send_json({"error": "not found"}, 404)

        data = self.read_json()
        messages = data.get("messages", [])
        combined = messages_text(messages)
        is_report = any("根据用户提供的数据生成结构化反馈报告" in str(m.get("content", ""))
                        for m in messages if isinstance(m, dict))
        match = re.search(r"\b(report|recover|short)\s+([\w-]+)(?:\s+([\w-]+))?", combined)
        kind, user_id, post_id = (match.group(1), match.group(2), match.group(3) or "17") if match else ("short", "unknown", "17")
        if is_report:
            user_id = re.search(r"关注方向：([\w-]+)", combined).group(1)

        with LOCK:
            count = COUNTS.get(user_id, 0) + 1
            COUNTS[user_id] = count
            event = {"peer": self.client_address[0], "time": datetime.now(timezone.utc).isoformat(), "count": count,
                     "kind": "report_generation" if is_report else "decision"}
            EVENTS.setdefault(user_id, []).append(event)
            should_block = False
            delay = 0
            if is_report and user_id in BLOCK_NEXT_REPORT:
                BLOCK_NEXT_REPORT.remove(user_id)
                should_block, delay = True, 120
            elif kind == "recover" and not is_report and count > 1 and user_id not in RECOVERY_BLOCKED:
                RECOVERY_BLOCKED.add(user_id)
                should_block, delay = True, 120

        print(json.dumps(dict(event, id=user_id)), flush=True)
        if should_block:
            time.sleep(delay)
        elif is_report:
            time.sleep(30)
        elif not is_report and kind == "short":
            time.sleep(1)
        elif not is_report and kind == "report":
            time.sleep(0.1)

        if is_report:
            content = json.dumps({"topics": [], "suggestions": [{"text": "可补充路线背景", "bodyQuote": "从北门出发。"}],
                                  "drafts": []}, ensure_ascii=False)
            return self.send_raw(response(content))

        # Subsequent recovery decision arrives with an assistant action and tool observation.
        if kind == "recover" and re.search(r'"tool"\s*:', combined):
            return self.send_raw(response(json.dumps({"type": "final", "answer": f"answer-{user_id}"}, ensure_ascii=False)))
        if kind == "report":
            focus = user_id
            decision = {"type": "action", "tool": "generate_feedback_report", "postId": post_id, "focus": focus}
        elif kind == "recover" and count == 1:
            decision = {"type": "action", "tool": "list_my_posts"}
        else:
            decision = {"type": "final", "answer": f"answer-{user_id}"}
        return self.send_raw(response(json.dumps(decision, ensure_ascii=False)))

    def send_raw(self, body):
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def main():
    port = int(os.environ.get("MOCK_PORT", "8000"))
    ThreadingHTTPServer((os.environ.get("MOCK_HOST", "0.0.0.0"), port), Handler).serve_forever()


if __name__ == "__main__":
    main()
