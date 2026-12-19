#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export DOCKER_CONFIG="$PWD/.runtime/docker" POLL=1000 APP_CONFIG='{}'
dc() { docker compose "$@"; }
tool() { dc run --rm -T tools python "$@"; }
load() {
  local mode=$1 rate=$2 name="$group-$1-$2"
  if [[ -f results/$name.ok ]]; then return; fi
  echo "$(date -Iseconds) $name"
  if [[ -e results/$name.log || -e results/$name.stop ]]; then
    local path=results/incomplete/$name-$(date +%s)
    mkdir -p "$path"; mv results/"$name".* "$path/"
  fi
  dc run --rm -T monitor python monitor.py "$name" >"results/$name.monitor" 2>&1 &
  local monitor=$!
  docker stats --format '{{json .}}' agentbench-a >"results/$name.docker.raw" &
  local stats=$!
  local code=0
  dc run --rm -T -e GROUP="$group" -e RUN="$name" -e MODE="$mode" -e RATE="$rate" -e JWT -e POST_ID=17 k6 run -q --no-usage-report --log-format raw --console-output="/results/$name.log" /load.js || code=$?
  touch "results/$name.stop"
  kill "$stats" || true
  wait "$monitor"
  if ((code)); then return "$code"; fi
  tool check.py "$name"
  touch "results/$name.ok"
}
mkdir -p results
dc up -d --wait mysql redis mock elasticsearch
dc exec -T redis redis-cli --no-auth-warning -a bench BITFIELD cnt:v1:knowpost:17 SET i32 32 8 SET i32 64 3 SET i32 128 0 >/dev/null
case "${1:-all}" in
  smoke|load|all)
    dc stop b
    for group in A B C; do
      export REV=6a87d2b APP_CONFIG='{}'
      if [[ $group == A ]]; then export REV=a1ea735; fi
      dc up -d a
      JWT=$(tool check.py ready a); export JWT
      load smoke 1
      if [[ ${1:-all} == smoke ]]; then continue; fi
      for rate in 5 15 30; do
        load warm "$rate"
        load steady "$rate"
      done
      export APP_CONFIG='{"server.tomcat.threads.max":8,"server.tomcat.threads.min-spare":2}'
      dc up -d a
      JWT=$(tool check.py ready a)
      for n in 1 2 3; do load burst "$n"; done
    done
    ;;
  recovery|run|task|backfill|resume|analyze) ;;
  *) exit 2;;
esac
for scenario in run task backfill resume; do
  case "${1:-all}" in
    all|recovery|"$scenario")
      export REV=6a87d2b APP_CONFIG='{}'
      if [[ $scenario == backfill || $scenario == resume ]]; then export POLL=5000; fi
      dc up -d a b
      tool check.py ready a b >/dev/null
      dc run --rm -T recovery python recovery.py --scenario "$scenario" "${@:2}"
      ;;
  esac
done
dc logs --no-log-prefix mock >results/mock.jsonl
tool analyze.py
