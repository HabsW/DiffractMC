#!/usr/bin/env bash
# Realistic busy-server benchmark run (real TCP bot players + portable bench plugin).
#
# usage: run-busy.sh <label> <stock|diffluence> [extra server -D/-XX flags...]
#   stock      = official Paper jar ($STOCK_JAR, default benchdata/jars/paper-26.3-263.jar)
#   diffluence = $DIFFLUENCE_JAR (default benchdata/jars/diffluence-dev.jar)
#
# env:
#   BENCH_DATA data dir for jars/caches/templates (default benchkit/data)
#   TEMPLATE   world template dir (default: $BENCH_DATA/templates/busy263); "fresh" = new world (+ BUILD=1 to build fixtures)
#   ROLES      bot roles (default t:40,a:15,e:25,b:20 = 100 players)
#   WARMUP     ticks after all players joined (default 2400)
#   MEASURE    measured ticks (default 6000)
#   JFR        1 = record JFR over the measure window (default 1)
#   PROPS      extra server.properties, comma-separated key=value (override the defaults above)
#   REDSTONE   VANILLA | ALTERNATE_CURRENT | EIGENCRAFT (paper-world-defaults misc.redstone-implementation)
#   XMX        heap (default 8G)
#   SERVER_CPUS / BOT_CPUS  taskset lists (default CCD0 V-cache 0-7,16-23 / CCD1 8-15,24-31)
#   KEEP_WORLD 1 = keep the world after the run (template creation)
#   DIFFLUENCE_BENCH_RUN  run root (default benchkit/runs)
set -euo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
LABEL="${1:?label}"; KIND="${2:?stock|diffluence}"; shift 2
JDK="${JDK:-/usr/lib/jvm/java-25-openjdk/bin}"
BENCH_DATA="${BENCH_DATA:-$KIT/data}"
MC="${MC:-26.3}"
case "$KIND" in
  stock) JAR="${STOCK_JAR:-$BENCH_DATA/jars/paper-26.3-263.jar}" ;;
  diffluence) JAR="${DIFFLUENCE_JAR:-$BENCH_DATA/jars/diffluence-dev.jar}" ;;
  *) echo "unknown kind $KIND"; exit 2 ;;
esac
JAR="$(readlink -f "$JAR")"
JARSHA="$(sha256sum "$JAR" | cut -c1-12)"
CACHE="$BENCH_DATA/cache/$KIND-$JARSHA"   # one paperclip extraction per jar build
TEMPLATE="${TEMPLATE:-$BENCH_DATA/templates/busy263}"
ROLES="${ROLES:-t:40,a:15,e:25,b:20}"
WARMUP="${WARMUP:-2400}"; MEASURE="${MEASURE:-6000}"; JFR="${JFR:-1}"
XMX="${XMX:-8G}"
SERVER_CPUS="${SERVER_CPUS:-0-7,16-23}"; BOT_CPUS="${BOT_CPUS:-8-15,24-31}"
NBOTS=0; IFS=',' read -ra parts <<< "$ROLES"; for p in "${parts[@]}"; do NBOTS=$((NBOTS + ${p#*:})); done
[[ "${BOTS:-1}" == 0 ]] && NBOTS=0
ROOT="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}"
RUN="$ROOT/busy/${LABEL}-$(date +%Y%m%dT%H%M%S)"
OUT="$RUN/out"
PORT="${PORT:-$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')}"
mkdir -p "$RUN" "$OUT" "$RUN/plugins" "$RUN/config"
if [[ "$TEMPLATE" != "fresh" ]]; then
  cp -a --reflink=always "$TEMPLATE"/. "$RUN"/
fi
printf 'eula=true\n' > "$RUN/eula.txt"
cat > "$RUN/server.properties" <<EOF
online-mode=false
server-port=$PORT
level-seed=${SEED:-diffluence}
max-players=250
allow-flight=true
spawn-protection=0
view-distance=10
simulation-distance=10
difficulty=normal
white-list=false
enforce-whitelist=false
motd=diffluence benchkit
EOF
if [[ -n "${PROPS:-}" ]]; then  # java.util.Properties keeps the last value of a repeated key
  tr ',' '\n' <<< "$PROPS" >> "$RUN/server.properties"
fi
if [[ -n "${REDSTONE:-}" ]]; then
  printf 'misc:\n  redstone-implementation: %s\n' "$REDSTONE" > "$RUN/config/paper-world-defaults.yml"
fi
if [[ "${FOLIA:-0}" == 1 ]]; then cp "$KIT/build/diffluence-bench-plugin-folia.jar" "$RUN/plugins/"; else cp "$KIT/build/diffluence-bench-plugin.jar" "$RUN/plugins/"; fi
if [[ -n "${PLUGINS_DIR:-}" ]]; then
  cp "$PLUGINS_DIR"/*.jar "$RUN/plugins/"
  cp -r "$KIT/compat/plugin-config/." "$RUN/plugins/"  # same overlay for stock and diffluence
fi
# identical posture for every config: no spark background profiler (it would overlap JFR), no bStats phone-home
mkdir -p "$RUN/plugins/spark" "$RUN/plugins/bStats"
printf '{\n  "backgroundProfiler": false\n}\n' > "$RUN/plugins/spark/config.json"
printf 'enabled: false\nserverUuid: 00000000-0000-0000-0000-000000000000\nlogFailedRequests: false\n' > "$RUN/plugins/bStats/config.yml"
# extra files copied into the run dir before start: RUN_FILES="name=/path[,name=/path]" (name may contain a subdir)
if [[ -n "${RUN_FILES:-}" ]]; then
  IFS=',' read -ra _rf <<< "$RUN_FILES"
  for kv in "${_rf[@]}"; do mkdir -p "$(dirname "$RUN/${kv%%=*}")"; cp -r --reflink=auto "${kv#*=}" "$RUN/${kv%%=*}"; done
fi
df -h /home | tail -1 | awk '{print "disk free before: "$4}'

if [[ "${GC:-g1}" == zgc ]]; then
  GCFLAGS=(-XX:+UseZGC -XX:+AlwaysPreTouch -XX:+DisableExplicitGC -XX:+PerfDisableSharedMem)
else  # Aikar's flags (community standard for Paper)
  GCFLAGS=(-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200
  -XX:+UnlockExperimentalVMOptions -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30
  -XX:G1MaxNewSizePercent=40 -XX:G1HeapRegionSize=8M -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5
  -XX:G1MixedGCCountTarget=4 -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90
  -XX:G1RSetUpdatingPauseTimePercent=5 -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1)
fi
# JVM_FLAGS replaces the GC flags (a server's own recommended flags); XMS defaults to XMX
[[ -n "${JVM_FLAGS:-}" ]] && IFS=", " read -ra GCFLAGS <<< "$JVM_FLAGS"   # comma or space separated
JFLAGS=(-Xms"${XMS:-$XMX}" -Xmx"$XMX" "${GCFLAGS[@]}"
  "-Xlog:gc*:file=$OUT/gc.log:time,uptime:filecount=0"
  -DbundlerRepoDir="$CACHE"
  -Dbench.out="$OUT" -Dbench.label="$LABEL" -Dbench.expect="$NBOTS" -Dbench.warmup="$WARMUP"
  -Dbench.measure="$MEASURE" -Dbench.jfr="$([[ $JFR == 1 ]] && echo true || echo false)"
  -Dbench.build="$([[ ${BUILD:-0} == 1 ]] && echo true || echo false)")

cd "$RUN"
mkfifo console.in
( exec 3<>console.in; sleep infinity ) &
HOLD=$!
# if this script dies early, never leave the FIFO holder or the bot swarm behind (a stuck holder keeps the
# campaign's output pipe open and stalls the chain)
trap 'kill ${LPID:-} $HOLD 2>/dev/null || true' EXIT
# SERVER_WRAP: command prefix, e.g. "systemd-run --user --scope -q -p MemoryMax=2G" (execs the server in place)
read -ra WRAP <<< "${SERVER_WRAP:-}"
"${WRAP[@]}" taskset -c "$SERVER_CPUS" "$JDK/java" "${JFLAGS[@]}" "$@" -jar "$JAR" --nogui < console.in > server.log 2>&1 &
SPID=$!
echo "run=$RUN server pid=$SPID kind=$KIND jar=$JARSHA flags=$*"
echo "$KIND $JAR $JARSHA $*" > "$OUT/config.txt"
python3 "$KIT/scripts/hostnoise.py" "$SPID" "$RUN/server.log" "$OUT" "$SERVER_CPUS" >/dev/null 2>&1 &
# HISTO=1: heap class histogram 30 s into the measure window (forces a full GC: profiling runs only)
if [[ "${HISTO:-0}" == 1 ]]; then
  ( until grep -q 'MEASURE start' "$RUN/server.log" 2>/dev/null; do sleep 2; kill -0 $SPID 2>/dev/null || exit; done
    sleep 30; "$JDK/jcmd" $SPID GC.class_histogram > "$OUT/histo.txt" 2>&1 ) &
fi
for i in $(seq 1 600); do
  grep -q 'Done (' server.log 2>/dev/null && break
  kill -0 $SPID 2>/dev/null || { echo "server died during startup"; tail -30 server.log; kill $HOLD; exit 20; }
  sleep 1
done
grep -q 'Done (' server.log || { echo "startup timeout"; kill $SPID; kill $HOLD; exit 20; }
# wait for fixture build (if any) to finish before players join
for i in $(seq 1 600); do grep -q 'bench: ready' server.log && break; sleep 1; done
LAYOUT="$(find world -name bench-layout.properties 2>/dev/null | head -1)"
CENTER="0,0"; [[ -n "$LAYOUT" ]] && CENTER="$(grep -E '^cx=' "$LAYOUT" | cut -d= -f2),$(grep -E '^cz=' "$LAYOUT" | cut -d= -f2)"
echo "town center=$CENTER"
if [[ -n "${CONSOLE_CMDS:-}" ]]; then
  # lines: <seconds-to-wait-before> <console command...>
  while read -r delay cmd; do [[ -z "$delay" || "$delay" == \#* ]] && continue; sleep "$delay"; echo "$cmd" > console.in; echo "console> $cmd" >> "$OUT/console-cmds.log"; done < "$CONSOLE_CMDS"
fi
LCP="$KIT/build/loadgen.jar:$BENCH_DATA/cache/stock/versions/$MC/paper-$MC.jar:$(find "$BENCH_DATA/cache/stock/libraries" -name '*.jar' | sort | tr '\n' ':')"
LPID=""
if [[ "${BOTS:-1}" != 0 ]]; then
  taskset -c "$BOT_CPUS" "$JDK/java" -Xmx1500M -XX:+UseParallelGC -cp "$LCP" diffluence.loadgen.LoadGen \
    --port="$PORT" --roles="$ROLES" --seed="${BOT_SEED:-7}" --vd=12 --join-ms="${JOIN_MS:-150}" \
    --center="$CENTER" \
    > loadgen.log 2>&1 &
  LPID=$!
fi
# loadgen needs the town centre: if the layout was just built, it's in the file now
deadline=$(( $(date +%s) + (WARMUP + MEASURE) / 20 + 900 ))
while kill -0 $SPID 2>/dev/null; do
  [[ -f "$OUT/summary.json" ]] && break
  if (( $(date +%s) > deadline )); then echo "measure timeout"; break; fi
  sleep 5
done
for i in $(seq 1 60); do kill -0 $SPID 2>/dev/null || break; sleep 1; done
[[ -n "$LPID" ]] && kill $LPID 2>/dev/null || true
if kill -0 $SPID 2>/dev/null; then echo stop > console.in; sleep 20; kill $SPID 2>/dev/null || true; fi
wait $SPID 2>/dev/null || true
kill $HOLD 2>/dev/null || true
rm -f console.in
tail -3 loadgen.log > "$OUT/loadgen-tail.txt" 2>/dev/null || true
cp server.log loadgen.log "$OUT/" 2>/dev/null || true
if [[ -f "$OUT/summary.json" && -f "$OUT/profile.jfr" && -d "$KIT/build/tools" ]]; then
  "$JDK/java" -cp "$KIT/build/tools" JfrSummary "$OUT/profile.jfr" > "$OUT/profile-summary.txt" 2>&1 || true
  [[ "${KEEP_JFR:-0}" == 1 ]] || rm -f "$OUT/profile.jfr"
fi
if [[ "${KEEP_WORLD:-0}" != 1 ]]; then
  find "$RUN" -mindepth 1 -maxdepth 1 ! -name out -exec rm -rf {} +
fi
df -h /home | tail -1 | awk '{print "disk free after: "$4}'
if [[ -f "$OUT/summary.json" ]]; then
  python3 -c "import json,sys,os; d=json.load(open(sys.argv[1])); h=os.path.join(os.path.dirname(sys.argv[1]),'host-summary.json'); hs=json.load(open(h)) if os.path.exists(h) else {}; print(' '.join(f'{k}={d[k]}' for k in ['meanMs','p50Ms','p99Ms','p999Ms','maxMs','tps','mainThreadCpuUtil','processCpuCores','gcCount','players']), 'ents=%d' % d['samples'][0]['entities'], 'foreign=%s mhz=%s' % (hs.get('foreignCoresMean'), hs.get('mhzMean')))" "$OUT/summary.json"
  echo "OUT=$OUT"; exit 0
fi
echo "no summary (INFRA)"; echo "OUT=$OUT"; exit 20
