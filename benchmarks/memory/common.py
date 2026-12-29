import hashlib
from datetime import datetime, timezone
import base64
import json
import time
import uuid
from pathlib import Path
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding


def encode(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=")

def issue(uid):
    key = serialization.load_pem_private_key(Path('.runtime/keys/private.pem').read_bytes(), None)
    now = int(time.time())
    header = {"alg":"RS256","kid":"zhiguang-key"}
    claims = dict(sub=str(uid),uid=uid,iss="zhiguang",iat=now,exp=now+43200,
                  token_type="access",jti=str(uuid.uuid4()),nickname="bench")
    data = b".".join(encode(json.dumps(x).encode()) for x in (header,claims))
    return (data+b"."+encode(key.sign(data,padding.PKCS1v15(),hashes.SHA256()))).decode()


def utc():
    return datetime.now(timezone.utc).isoformat()

def dump(value):
    return json.dumps(value,ensure_ascii=False,default=str)

def hashes_for_run():
    return {f:hashlib.sha256(Path(f).read_bytes()).hexdigest() for f in
            (".runtime/app.jar",".runtime/schema.sql","cases/memory_eval.jsonl","scorers.py","proxy.py")}

def cases():
    rows = [json.loads(line) for line in Path("cases/memory_eval.jsonl").read_text().splitlines()]
    if len({r["case_id"] for r in rows}) != len(rows):
        raise ValueError("duplicate")
    return rows
