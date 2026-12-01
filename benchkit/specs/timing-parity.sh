#!/usr/bin/env bash
# Exact per-tick timing of pistons, TNT, falling blocks and dispensers at 5 far-apart sites (superflat, no players).
# usage: timing-parity.sh <name> <label=jar|stock> ...   e.g. timing-parity.sh t1 stock new=/path.jar
# Compare the files: diff runs/timing-t1-stock.tsv runs/timing-t1-new.tsv   (no output = same timing)
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
export DIFFLUENCE_BENCH_RUN="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}" SERVER_CPUS="${SERVER_CPUS:-8-15,24-31}" BOT_CPUS="${BOT_CPUS:-8-15,24-31}"
export TEMPLATE=fresh BOTS=0 WARMUP="${WARMUP:-100}" MEASURE="${MEASURE:-500}" JFR=0 XMX=3G SEED=parity
export PROPS="level-type=minecraft\:flat,generate-structures=false"
export PLUGINS_DIR="${PLUGINS_DIR:-$KIT/build/timing-plugins}"
NAME="${1:?name}"; shift
for spec in "$@"; do
  label="${spec%%=*}"; jar="${spec#*=}"
  out="$DIFFLUENCE_BENCH_RUN/timing-$NAME-$label.tsv"
  if [[ "$label" == stock* ]]; then
    nice -n 5 bash "$KIT/scripts/run-busy.sh" "timing-$NAME-$label" stock -Dtiming.out="$out" 2>&1 | tail -1
  else
    DIFFLUENCE_JAR="$jar" nice -n 5 bash "$KIT/scripts/run-busy.sh" "timing-$NAME-$label" diffluence -Dtiming.out="$out" 2>&1 | tail -1
  fi
  echo "TIMING-DONE $label $(wc -l < "$out" 2>/dev/null)"
done
