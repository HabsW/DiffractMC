#!/usr/bin/env bash
# Starts Diffract (Linux). MEMORY is the heap size: default 2G with 4 or fewer CPU threads, otherwise 6G.
# Small machines get the Parallel GC, which needs the least memory; bigger ones get G1 with Aikar's flags.
set -euo pipefail
cd "$(dirname "$0")"
JAR="${JAR:-$(ls diffract-*.jar dist/diffract-*.jar 2>/dev/null | grep -v -- '-dev\.jar$' | sort -V | tail -1 || true)}"
if [ -z "$JAR" ]; then echo "no diffract-*.jar here: put start.sh next to the jar or set JAR=path" >&2; exit 1; fi
if [ "$(nproc)" -le 4 ]; then
  GC=(-XX:+UseParallelGC -XX:+UseCompactObjectHeaders -XX:+DisableExplicitGC)
  exec java -Xms256M -Xmx"${MEMORY:-2G}" "${GC[@]}" -jar "$JAR" --nogui "$@"
fi
MEMORY="${MEMORY:-6G}"
GC=(-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 -XX:+UnlockExperimentalVMOptions
  -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40
  -XX:G1HeapRegionSize=8M -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4
  -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5
  -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1)
exec java -Xms"$MEMORY" -Xmx"$MEMORY" "${GC[@]}" -jar "$JAR" --nogui "$@"
