#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p .runtime/{keys,offline} results

jdk=maven:3.9.9-eclipse-temurin-21
for image in "$jdk" python:3.12-slim grafana/k6:1.4.2 mysql:8.0 redis:7.4 apache/kafka:3.9.2 zhiguang-elasticsearch:latest; do
  docker image inspect --format '{{.Id}} {{.RepoTags}}' "$image"
done

if [[ ! -d .runtime/offline/repository ]]; then
  if [[ -d ../feed/.runtime/offline/repository ]]; then
    cache=../feed/.runtime/offline
  elif [[ -d ../agent/.runtime/m2/repository ]]; then
    cache=../agent/.runtime/m2
  else
    cache="$HOME/.m2"
  fi
  echo "Reusing Maven cache from $cache"
  cp -a "$cache/repository" .runtime/offline/
fi

if [[ ! -s .runtime/keys/private.pem ]]; then
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out .runtime/keys/private.pem 2>/dev/null
fi
openssl pkey -in .runtime/keys/private.pem -pubout -out .runtime/keys/public.pem

rev=$(git -C ../.. rev-parse HEAD)
echo "$rev" | tee .runtime/revision
git -C ../.. diff --binary "$rev" -- pom.xml src/main > .runtime/source.patch

src=$(mktemp -d "$PWD/.runtime/src-XXXXXX")
trap 'rm -rf "$src"' EXIT
git -C ../.. archive "$rev" pom.xml src/main | tar -x -C "$src"
if [[ -s .runtime/source.patch ]]; then
  patch -s -d "$src" -p1 < .runtime/source.patch
fi
docker run --rm --network none -v "$src:/work" -w /work -v "$PWD/.runtime/offline:/root/.m2" "$jdk" \
  mvn -B -o -Dmaven.test.skip=true package
cp "$src"/target/*.jar .runtime/app.jar
sha256sum .runtime/app.jar

python3 - <<'PY'
import base64
import json
import subprocess
import time
import uuid
from pathlib import Path

def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")

key_path = Path(".runtime/keys/private.pem")
out_path = Path(".runtime/tokens.json")
now = int(time.time())
header_b64 = b64u(json.dumps({"alg": "RS256", "kid": "zhiguang-key", "typ": "JWT"}, separators=(",", ":")).encode("utf-8"))

# Build all unsigned JWT payloads and sign in parallel using openssl? 2000 serial openssl calls takes ~3-5s on Linux, or use python cryptography if installed.
use_crypto = False
try:
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding
    priv = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    use_crypto = True
except Exception:
    pass

tokens = []
if use_crypto:
    print("Signing 2000 JWTs with cryptography library...")
    for uid in range(1, 2001):
        claims = {
            "sub": str(uid),
            "uid": uid,
            "iss": "zhiguang",
            "iat": now,
            "exp": now + 43200,
            "token_type": "access",
            "jti": str(uuid.uuid4()),
            "nickname": f"压测用户{uid:04d}",
        }
        payload_b64 = b64u(json.dumps(claims, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
        signing_input = f"{header_b64}.{payload_b64}".encode("ascii")
        sig = priv.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
        tokens.append(f"{header_b64}.{payload_b64}.{b64u(sig)}")
else:
    print("Signing 2000 JWTs with openssl CLI...")
    for uid in range(1, 2001):
        claims = {
            "sub": str(uid),
            "uid": uid,
            "iss": "zhiguang",
            "iat": now,
            "exp": now + 43200,
            "token_type": "access",
            "jti": str(uuid.uuid4()),
            "nickname": f"压测用户{uid:04d}",
        }
        payload_b64 = b64u(json.dumps(claims, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
        signing_input = f"{header_b64}.{payload_b64}".encode("ascii")
        proc = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(key_path)],
            input=signing_input,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=True,
        )
        tokens.append(f"{header_b64}.{payload_b64}.{b64u(proc.stdout)}")

out_path.write_text(json.dumps(tokens), encoding="utf-8")
print(f"Wrote {len(tokens)} tokens to {out_path} ({out_path.stat().st_size} bytes)")
PY
