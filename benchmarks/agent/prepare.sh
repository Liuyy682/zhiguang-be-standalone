#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p .runtime/{docker,keys,m2,lib} results
export DOCKER_CONFIG="$PWD/.runtime/docker"
jdk=maven:3.9.9-eclipse-temurin-21
for image in "$jdk" python:3.12-slim grafana/k6:1.4.2 mysql:8.0 redis:7.4 zhiguang-elasticsearch:latest; do
  docker image inspect "$image" >/dev/null 2>&1 || docker pull "$image"
  docker image inspect --format '{{.Id}} {{.RepoDigests}}' "$image"
done
docker run --rm -v "$PWD/.runtime/lib:/libbench" python:3.12-slim sh -ec '
  export PYTHONPATH=/libbench
  python -c "import pymysql, cryptography" || pip install --disable-pip-version-check -t /libbench PyMySQL==1.1.2 cryptography==46.0.5'
cache=()
if [[ -d "$HOME/.m2/repository" ]]; then cache=(-v "$HOME/.m2/repository:/cache:ro"); fi
docker run --rm "${cache[@]}" -v "$PWD/.runtime:/work" -w /work "$jdk" sh -ec '
  if [ -d /cache ] && [ ! -d m2/repository ]; then cp -r /cache m2/repository; fi
  if [ ! -s keys/private.pem ]; then openssl genpkey -algorithm RSA -out keys/private.pem 2>/dev/null; fi
  openssl pkey -in keys/private.pem -pubout -out keys/public.pem'
cat > .runtime/m2/settings.xml <<EOF
<settings><mirrors><mirror><id>central</id><url>https://repo.maven.apache.org/maven2</url><mirrorOf>*,!central</mirrorOf></mirror></mirrors></settings>
EOF
for rev in a1ea735 6a87d2b; do
  git rev-parse "$rev"
  git -C ../.. archive "$rev" pom.xml src/main | docker run --rm -i -v "$PWD/.runtime:/work" -v "$PWD/.runtime/m2:/root/.m2" "$jdk" sh -ec '
    cd /tmp && tar xf -
    mvn -B -o -Dmaven.test.skip=true package || mvn -B -Dmaven.test.skip=true package
    cp target/*.jar /work/"$1".jar' sh "$rev"
done
