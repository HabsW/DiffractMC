#!/usr/bin/env bash
# Exact redstone/hopper parity: deterministic contraptions at 6 sites in a superflat world (no players).
# usage: redstone-parity.sh <name> <label=jar|stock> ...   e.g. redstone-parity.sh rp1 stock m1b=/path.jar m2a=/path.jar
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
export DIFFLUENCE_BENCH_RUN="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}" SERVER_CPUS="${SERVER_CPUS:-8-15,24-31}" BOT_CPUS="${BOT_CPUS:-8-15,24-31}"
export TEMPLATE=fresh BOTS=0 WARMUP="${WARMUP:-200}" MEASURE="${MEASURE:-2400}" JFR=0 XMX=3G
export PROPS="level-type=minecraft\:flat,generate-structures=false,pause-when-empty-seconds=-1"  # no players online: an idle pause would stop the test
export PLUGINS_DIR="${PLUGINS_DIR:-$KIT/build/parity-plugins}"
NAME="${1:?name}"; shift
for spec in "$@"; do
  label="${spec%%=*}"; jar="${spec#*=}"
  out="$DIFFLUENCE_BENCH_RUN/rparity-$NAME-$label.tsv"
  if [[ "$label" == stock ]]; then
    SEED=parity nice -n 19 bash "$KIT/scripts/run-busy.sh" "rparity-$NAME-$label" stock -Dparity.out="$out" -Dparity.contraptions=true 2>&1 | tail -1
  else
    SEED=parity DIFFLUENCE_JAR="$jar" nice -n 19 bash "$KIT/scripts/run-busy.sh" "rparity-$NAME-$label" diffluence -Dparity.out="$out" -Dparity.contraptions=true 2>&1 | tail -1
  fi
  echo "RPARITY-DONE $label"
done
