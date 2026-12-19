import base64
import json
import time
import uuid
from pathlib import Path
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

POST_ID = 17

def encode(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=")

def issue(uid):
    key = serialization.load_pem_private_key(Path('/keys/private.pem').read_bytes(), None)
    now = int(time.time())
    header = {"alg":"RS256","kid":"zhiguang-key"}
    claims = dict(sub=str(uid),uid=uid,iss="zhiguang",iat=now,exp=now+43200,
                  token_type="access",jti=str(uuid.uuid4()),nickname="bench")
    data = b".".join(encode(json.dumps(x).encode()) for x in (header,claims))
    return (data+b"."+encode(key.sign(data,padding.PKCS1v15(),hashes.SHA256()))).decode()

token = issue(1)
