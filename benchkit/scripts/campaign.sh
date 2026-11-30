#!/usr/bin/env bash
# Interleaved A/B campaign. usage: campaign.sh <spec-file> [reps]
# spec lines: <name> <stock|diffluence> [ENV=VALUE ...] [-Dflag ... -XXflag ...]   ('#' comments)
# Every rep runs all configs; the order rotates per rep so position effects cancel across reps.
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
SPEC="${1:?spec file}"; REPS="${2:-3}"
export DIFFLUENCE_BENCH_RUN="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}"
TAG="${CAMPAIGN:-$(basename "$SPEC" .spec)}-$(date +%Y%m%dT%H%M%S)"
LOG="$DIFFLUENCE_BENCH_RUN/campaign-$TAG.log"
mapfile -t LINES < <(grep -vE '^\s*(#|$)' "$SPEC")
df -h /home | tail -1 | tee -a "$LOG"
N=${#LINES[@]}
for rep in $(seq 1 "$REPS"); do
  # rotate the order every rep so position-in-rep effects (slow host drift) cancel across reps
  for k in $(seq 0 $((N - 1))); do
    line="${LINES[$(( (k + rep - 1) % N ))]}"
    read -ra tok <<< "$line"
    name="${tok[0]}"; kind="${tok[1]}"; envs=(); flags=()
    for t in "${tok[@]:2}"; do
      if [[ "$t" =~ ^[A-Z_]+= ]]; then envs+=("$t"); else flags+=("$t"); fi
    done
    echo "=== rep $rep $name ($kind ${envs[*]} ${flags[*]}) ===" | tee -a "$LOG"
    env "${envs[@]}" "$KIT/scripts/run-busy.sh" "$TAG-$name-r$rep" "$kind" "${flags[@]}" 2>&1 | tail -3 | tee -a "$LOG"
  done
done
df -h /home | tail -1 | tee -a "$LOG"
python3 "$KIT/scripts/compare.py" "$DIFFLUENCE_BENCH_RUN/busy" --match "$TAG" | tee -a "$LOG"
echo "CAMPAIGN-DONE $TAG" | tee -a "$LOG"
