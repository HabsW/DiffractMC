#!/usr/bin/env bash
# Starts Diffract. MEMORY is the heap size (default 2G). Small machines (4 or fewer CPU threads) get the
# Parallel GC, which needs the least memory; bigger ones get G1 with Aikar's flags.
set -euo pipefail
cd "$(dirname "$0")"
JAR="${JAR:-$(ls diffract-*.jar | sort -V | tail -1)}"
MEMORY="${MEMORY:-2G}"
if [ "$(nproc)" -le 4 ]; then
  GC=(-XX:+UseParallelGC -XX:+UseCompactObjectHeaders -XX:+DisableExplicitGC)
  exec java -Xms256M -Xmx"$MEMORY" "${GC[@]}" -jar "$JAR" --nogui "$@"
fi
GC=(-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 -XX:+UnlockExperimentalVMOptions
  -XX:+DisableExplicitGC -XX:+AlwaysPreTouch -XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40
  -XX:G1HeapRegionSize=8M -XX:G1ReservePercent=20 -XX:G1HeapWastePercent=5 -XX:G1MixedGCCountTarget=4
  -XX:InitiatingHeapOccupancyPercent=15 -XX:G1MixedGCLiveThresholdPercent=90 -XX:G1RSetUpdatingPauseTimePercent=5
  -XX:SurvivorRatio=32 -XX:+PerfDisableSharedMem -XX:MaxTenuringThreshold=1)
exec java -Xms"$MEMORY" -Xmx"$MEMORY" "${GC[@]}" -jar "$JAR" --nogui "$@"
