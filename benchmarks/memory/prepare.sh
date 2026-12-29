#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p .runtime/{keys,m2,lib} results
rev=HEAD
dirty=false
if [[ $# == 2 && $1 == --rev ]]; then
  rev=$(git rev-parse --verify "$2^{commit}")
  git -C ../.. archive "$rev" pom.xml src/main db/schema.sql >.runtime/source.tar
elif [[ $# == 0 ]]; then
  tar -C ../.. -cf .runtime/source.tar pom.xml src/main db/schema.sql
  if [[ -n $(git status --porcelain) ]]; then dirty=true; fi
else exit 2; fi
tar -xOf .runtime/source.tar db/schema.sql >.runtime/schema.sql
jdk=maven:3.9.9-eclipse-temurin-21
images=("$jdk" python:3.12-slim mysql:8.0 redis:7.4)
for image in "${images[@]}"; do
  docker image inspect "$image" >/dev/null 2>&1 || docker pull "$image"
done
docker run --rm -v "$PWD/.runtime/lib:/libbench" python:3.12-slim sh -ec '
  export PYTHONPATH=/libbench
  python -c "import pymysql, cryptography" || pip install -t /libbench PyMySQL cryptography'
cache=()
if [[ -d "$HOME/.m2/repository" ]]; then cache=(-v "$HOME/.m2/repository:/cache:ro"); fi
docker run --rm "${cache[@]}" -v "$PWD/.runtime:/work" -v "$PWD/.runtime/m2:/root/.m2" "$jdk" sh -ec '
  if [ -d /cache ] && [ ! -d /root/.m2/repository ]; then cp -r /cache /root/.m2/repository; fi
  cd /tmp && tar xf /work/source.tar
  openssl genpkey -algorithm RSA -out /work/keys/private.pem 2>/dev/null
  openssl pkey -in /work/keys/private.pem -pubout -out /work/keys/public.pem
  mvn -B -o -Dmaven.test.skip=true package || mvn -B -Dmaven.test.skip=true package
  cp target/*.jar /work/app.jar'
docker image inspect "${images[@]}" | python3 -c 'import json,sys
images={i["Id"]:i["RepoDigests"] for i in json.load(sys.stdin)}
print(json.dumps(dict(git=sys.argv[1],dirty=sys.argv[2]=="true",images=images)))' "$(git rev-parse "$rev")" "$dirty" >.runtime/build.json
