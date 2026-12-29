#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
cmd=${1:-}; shift || true
export PYTHONPATH="$PWD/.runtime/lib" TZ=UTC
case "$cmd" in
  unit-test) exec python3 -m unittest discover -s tests -v ;;
  analyze) exec python3 analyze.py "$@" ;;
  mock-smoke) set -- --cases cross_session_reuse1,preference_update3,preference_reversal1,scene_isolation_override1,negative_anti_pollution4,ambiguous_followup3 "$@" ;;
  mock-all) ;;
  real) : "${DEEPSEEK_API_KEY:?missing API key}" ;;
  *) echo "mock-smoke | mock-all | real | analyze DIR | unit-test"; exit 2 ;;
esac
revision=()
args=()
while (( $# )); do
  if [[ $1 == --rev ]]; then
    [[ $# -ge 2 && -n $2 && $2 != -* && ${#revision[@]} == 0 ]] || exit 2
    revision=(--rev "$2")
    shift 2
  else
    args+=("$1")
    shift
  fi
done
set -- "${args[@]}"
export MODE=mock
if [[ $cmd == real ]]; then export MODE=real; else unset DEEPSEEK_API_KEY; fi
if [[ ${LOCAL:-0} == 1 ]]; then
  [[ $MODE == mock && ${#revision[@]} == 0 ]] || exit 2
  exec python3 eval.py "$@" --mode mock
fi
./prepare.sh "${revision[@]}"
trap 'docker compose down' EXIT
docker compose up -d --wait mysql redis proxy app
docker compose run --rm runner python eval.py "$@" --mode "$MODE"
