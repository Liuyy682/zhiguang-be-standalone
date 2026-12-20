#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p .runtime/{keys,offline} results
jdk=maven:3.9.9-eclipse-temurin-21
for image in "$jdk" python:3.12-slim grafana/k6:1.4.2 mysql:8.0 redis:7.4 zhiguang-elasticsearch:latest; do
  docker image inspect --format '{{.Id}} {{.RepoTags}}' "$image"
done
if [[ ! -d .runtime/offline/repository ]]; then
  cache=../agent/.runtime/m2
  if [[ ! -d $cache/repository ]]; then cache="$HOME/.m2"; fi
  cp -a "$cache/repository" .runtime/offline/
fi
if [[ ! -s .runtime/keys/private.pem ]]; then
  openssl genpkey -algorithm RSA -out .runtime/keys/private.pem 2>/dev/null
fi
openssl pkey -in .runtime/keys/private.pem -pubout -out .runtime/keys/public.pem
rev=$(git rev-parse HEAD)
echo "$rev" | tee .runtime/revision
git -C ../.. diff --binary "$rev" -- pom.xml src/main > .runtime/source.patch
sha256sum .runtime/source.patch
for group in C B A; do
  src=$(mktemp -d "$PWD/.runtime/src-$group-XXXXXX")
  git -C ../.. archive "$rev" pom.xml src/main | tar -x -C "$src"
  if [[ -s .runtime/source.patch ]]; then patch -s -d "$src" -p1 < .runtime/source.patch; fi
  python3 variant.py "$src" "$group"
  docker run --rm --network none -v "$src:/work" -w /work -v "$PWD/.runtime/offline:/root/.m2" "$jdk" \
    mvn -B -o -Dmaven.test.skip=true package
  cp "$src"/target/*.jar ".runtime/$group.jar"
  sha256sum ".runtime/$group.jar"
done
