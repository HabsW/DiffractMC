#!/usr/bin/env bash
# Startup time and idle cost with nobody online.
#   idle.sh <label> <jar> [server flags...]
# Env: TEMPLATE (world, default busy263), SERVER_CPUS, SERVER_WRAP, XMX, XMS, JVM_FLAGS, RUN_FILES, BENCH_DATA,
#      DIFFLUENCE_BENCH_RUN, IDLE_WAIT (s before measuring, default 120), IDLE_MEASURE (s, default 60).
# Prints: label boot_s done_s idle_cores rss_mb and writes <run>/out/idle.json.
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
LABEL="${1:?label}"; JAR="$(readlink -f "${2:?jar}")"; shift 2
JDK="${JDK:-/usr/lib/jvm/java-25-openjdk/bin}"
BENCH_DATA="${BENCH_DATA:-$KIT/data}"
TEMPLATE="${TEMPLATE:-$BENCH_DATA/templates/busy263}"
XMX="${XMX:-1200M}"; SERVER_CPUS="${SERVER_CPUS:-8,9}"
ROOT="${DIFFLUENCE_BENCH_RUN:-$KIT/runs}"
RUN="$ROOT/idle/${LABEL}-$(date +%Y%m%dT%H%M%S)"; OUT="$RUN/out"
mkdir -p "$OUT" "$RUN/config"
cp -a --reflink=always "$TEMPLATE"/. "$RUN"/
PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()')"
printf 'eula=true\n' > "$RUN/eula.txt"
printf 'online-mode=false\nserver-port=%s\nview-distance=10\nsimulation-distance=10\n' "$PORT" > "$RUN/server.properties"
if [[ -n "${RUN_FILES:-}" ]]; then
  IFS=',' read -ra _rf <<< "$RUN_FILES"
  for kv in "${_rf[@]}"; do mkdir -p "$(dirname "$RUN/${kv%%=*}")"; cp -r --reflink=auto "${kv#*=}" "$RUN/${kv%%=*}"; done
fi
GCFLAGS=(-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 -XX:+UnlockExperimentalVMOptions
  -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1HeapRegionSize=8M
  -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4 -XX:InitiatingHeapOccupancyPercent=15
  -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5 -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem
  -XX:MaxTenuringThreshold=1)
[[ -n "${JVM_FLAGS:-}" ]] && IFS=", " read -ra GCFLAGS <<< "$JVM_FLAGS"
cd "$RUN"
mkfifo console.in
( exec 3<>console.in; sleep infinity ) & HOLD=$!
trap 'kill $HOLD 2>/dev/null || true' EXIT
read -ra WRAP <<< "${SERVER_WRAP:-}"
T0=$(date +%s.%N)
"${WRAP[@]}" taskset -c "$SERVER_CPUS" "$JDK/java" -Xms"${XMS:-$XMX}" -Xmx"$XMX" "${GCFLAGS[@]}" \
  -DbundlerRepoDir="$BENCH_DATA/cache/idle-$(sha256sum "$JAR" | cut -c1-12)" "$@" -jar "$JAR" --nogui \
  < console.in > server.log 2>&1 &
SPID=$!
for i in $(seq 1 1200); do grep -q 'Done (' server.log 2>/dev/null && break; kill -0 $SPID 2>/dev/null || { echo "$LABEL died"; tail -5 server.log; exit 20; }; sleep 0.25; done
T1=$(date +%s.%N)
DONE_S="$(grep -oE 'Done \(([0-9.]+)s\)' server.log | grep -oE '[0-9.]+' | head -1)"
sleep "${IDLE_WAIT:-120}"
cpu() { awk '{print $14+$15}' /proc/$SPID/stat; }
c0=$(cpu); w0=$(date +%s.%N)
sleep "${IDLE_MEASURE:-60}"
c1=$(cpu); w1=$(date +%s.%N)
RSS=$(awk '/VmRSS/{print int($2/1024)}' /proc/$SPID/status)
HZ=$(getconf CLK_TCK)
read -r BOOT IDLE <<< "$(python3 -c "print(round($T1-$T0,2), round(($c1-$c0)/$HZ/($w1-$w0),4))")"
echo stop > console.in
for i in $(seq 1 120); do kill -0 $SPID 2>/dev/null || break; sleep 1; done
kill -9 $SPID 2>/dev/null
printf '{"label": "%s", "bootWallS": %s, "doneS": "%s", "idleCores": %s, "rssMB": %s}\n' "$LABEL" "$BOOT" "$DONE_S" "$IDLE" "$RSS" > "$OUT/idle.json"
cp server.log "$OUT/"
find "$RUN" -mindepth 1 -maxdepth 1 ! -name out -exec rm -rf {} +
echo "$LABEL boot=${BOOT}s done=${DONE_S}s idle=${IDLE} cores rss=${RSS}MB"
