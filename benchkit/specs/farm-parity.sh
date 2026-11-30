#!/usr/bin/env bash
# Mob-farm proxy + exact contraptions at 6 sites (superflat), one bot at spawn; stock vs Difflux, REPS reps.
# usage: farm-parity.sh <name> <difflux jar> [reps]
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"; R="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}"
NAME="${1:?name}"; JAR="${2:?jar}"; REPS="${3:-2}"
export DIFFLUENCE_BENCH_RUN="$R" SERVER_CPUS="${SERVER_CPUS:-8-15,24-31}" BOT_CPUS="${BOT_CPUS:-8-15,24-31}"
export TEMPLATE=fresh ROLES=t:1 WARMUP="${WARMUP:-200}" MEASURE="${MEASURE:-4800}" JFR=0 XMX=3G
export PROPS="level-type=minecraft\:flat,generate-structures=false"
export PLUGINS_DIR="$KIT/build/parity-plugins"
for r in $(seq 1 "$REPS"); do
  for kind in stock difflux; do
    out="$R/farm-$NAME-$kind-r$r.tsv"
    if [[ $kind == stock ]]; then
      SEED=parity nice -n 19 bash "$KIT/scripts/run-busy.sh" "farm-$NAME-$kind-r$r" stock -Dparity.out="$out" -Dparity.contraptions=true -Dparity.farms=true ${EXTRA:-} 2>&1 | tail -1
    else
      SEED=parity DIFFLUENCE_JAR="$JAR" nice -n 19 bash "$KIT/scripts/run-busy.sh" "farm-$NAME-$kind-r$r" diffluence -Dparity.out="$out" -Dparity.contraptions=true -Dparity.farms=true ${EXTRA:-} 2>&1 | tail -1
    fi
  done
done
echo FARM-PARITY-DONE
