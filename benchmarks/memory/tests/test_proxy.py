import http.client
import json
import os
import threading
import time
import unittest
from unittest.mock import patch
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import proxy
from scorers import usage


class Upstream(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_POST(self):
        data=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.received.append((self.path,self.headers["Authorization"],data))
        if data["model"]=="slow":
            time.sleep(.15)
            return
        self.send_response(429)
        self.end_headers()
        self.wfile.write(b'{"error":"private-key incoming-token"}')


class ProxyTest(unittest.TestCase):
    def start(self,handler):
        server=ThreadingHTTPServer(("127.0.0.1",0),handler)
        server.received=[]
        threading.Thread(target=server.serve_forever,daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server

    def test_real(self):
        upstream=self.start(Upstream)
        server=self.start(proxy.Handler)
        origin="http://127.0.0.1:"+str(upstream.server_port)
        data=dict(model="orig",tools=[{}],thinking={"type":"disabled"},max_tokens=25,
                  messages=[dict(role="system",content="你是知光助手。")])
        for path,base,model in [("/chat/completions?trace=1",origin+"/v1/","new"),("/v1/chat/completions",origin,"")]:
            w=proxy.Window()
            owner=dict(run_id="1")
            w.control("/open",owner)
            with patch.object(proxy,"window",w),patch.dict(os.environ,MODE="real",UPSTREAM=origin if model else base,
                    DEEPSEEK_UPSTREAM_BASE_URL=base if model else "",
                    DEEPSEEK_API_KEY="private-key",DEEPSEEK_UPSTREAM_MODEL=model):
                c=http.client.HTTPConnection("127.0.0.1",server.server_port,timeout=3)
                raw=json.dumps(data).encode()
                c.request("POST",path,[raw[:8],raw[8:]] if model else raw,
                          {"Authorization":"Bearer incoming-token",**({"Transfer-Encoding":"identity, Chunked"} if model else {})},encode_chunked=bool(model))
                res=c.getresponse()
                self.assertEqual(res.status,429)
                self.assertIn(b"private-key",res.read())
                c.close()
            self.assertEqual(upstream.received[-1],(("/v1" if model else "")+"/chat/completions","Bearer private-key",dict(data,model=model or "orig")))
            record=w.control("/close",owner)
            self.assertEqual(record["events"][0]["owner"],owner)
            self.assertNotRegex(str(record),"incoming-token|private-key")
        with self.assertRaises(TimeoutError):
            proxy.forward(dict(data,model="slow"),origin,"key","",.03)
        self.assertEqual(len(upstream.received),3)

    def test_windows(self):
        w=proxy.Window()
        owner={"run_id":"a"}
        w.control("/open",owner)
        self.assertEqual(w.begin(),owner)
        with self.assertRaises(ValueError): w.control("/close",owner)
        w.finish(dict(owner={"run_id":"b"}))
        self.assertIn("late",w.errors)
        w.control("/close",owner)
        self.assertIsNone(w.begin())
        self.assertIn("ambiguous",w.errors)

    def test_usage(self):
        self.assertIsNone(usage({})["prompt"])
        self.assertEqual(usage({"usage":{"prompt_tokens":0}})["prompt"],0)
        self.assertEqual(usage({"usage":{"prompt_cache_hit_tokens":5}})["cached"],5)
        self.assertEqual(usage({"usage":{"prompt_tokens_details":{"cached_tokens":0}}})["cached"],0)

    def test_protocol(self):
        self.assertEqual(proxy.classify([]),"unknown")
        def extract(s):
            messages=[dict(role="system",content="仅从用户本人"),dict(role="user",content=json.dumps([s]))]
            r=proxy.mock(messages)["choices"][0]
            self.assertEqual(r["finish_reason"],"stop")
            return json.loads(r["message"]["content"])["candidates"]
        s="我今后偏好“步行”"
        self.assertEqual(extract(s),[dict(content=s,evidence=s,category="USER_PREFERENCE")])
        self.assertEqual(extract("朋友说我以后偏好步行"),[])

class Extraction(unittest.TestCase):
    def test_protocols(self):
        text = "我以后都坐地铁"
        def result(payload):
            messages = [dict(role="system", content="仅从用户本人"), dict(role="user", content=json.dumps(payload))]
            return json.loads(proxy.mock(messages)["choices"][0]["message"]["content"])
        self.assertEqual(result([text]), {"candidates":[dict(category="USER_PREFERENCE",content=text,evidence=text)]})
        for previous, action in [(None,"ADD"), ("骑车","SUPERSEDE"), (text,"SKIP")]:
            rows = [dict(ref="M1",memoryKey="TRANSPORT_MODE",content=previous)] if previous else []
            op, = result(dict(inputs=[dict(text=text)],existingMemories=rows))["operations"]
            self.assertEqual((op["action"],op["targetRef"],op["memoryKey"]),
                             (action,"M1" if previous else None,"TRANSPORT_MODE"))

class SceneTest(unittest.TestCase):
    def test_disambiguation(self):
        rows = [dict(ref=ref,sceneKey=scene,memoryKey="BUDGET_LIMIT",content="旧")
                for ref,scene in [("M1","GLOBAL"),("M2","TRAVEL_GUIDE")]]

        def operations(text, topic=None, existing=rows):
            payload = dict(inputs=[dict(text=text)],topicScene=topic,existingMemories=existing)
            response = proxy.mock([dict(role="system",content="仅从用户本人 sceneKey"),
                                   dict(role="user",content=json.dumps(payload))])
            return json.loads(response["choices"][0]["message"]["content"])["operations"]

        self.assertEqual(operations("以后预算300"),[])
        self.assertEqual(operations("以后预算300","TRAVEL_GUIDE")[0]["targetRef"],"M2")
        self.assertEqual(operations("以后预算300",existing=rows[1:])[0]["sceneKey"],"TRAVEL_GUIDE")
        self.assertEqual(operations("以后所有内容预算300","TRAVEL_GUIDE")[0]["targetRef"],"M1")
        self.assertEqual(operations("以后技术文章预算300")[0]["action"],"ADD")
        self.assertEqual(operations("我以后写所有内容都要源码")[0]["sceneKey"],"GLOBAL")
