#!/usr/bin/env bash
# Build benchkit: loadgen (bot swarm) + bench plugin + JFR summarizer. Compiles against the stock
# Paper extraction in $BENCH_DATA/cache/stock (only vanilla protocol classes / Paper API are used).
set -euo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
JDK="${JDK:-/usr/lib/jvm/java-25-openjdk/bin}"
BENCH_DATA="${BENCH_DATA:-$KIT/data}"
MC="${MC:-26.3}"
STOCK="$BENCH_DATA/cache/stock"
if [[ ! -f "$STOCK/versions/$MC/paper-$MC.jar" ]]; then # first run: unpack the official Paper jar
  PAPER="${STOCK_JAR:-$BENCH_DATA/jars/paper-26.3-263.jar}"
  [[ -f "$PAPER" ]] || { echo "put the official Paper jar at $PAPER first (or set STOCK_JAR)"; exit 2; }
  mkdir -p "$STOCK"; (cd "$STOCK" && "$JDK/java" -Dpaperclip.patchonly=true -jar "$PAPER")
fi
LIBCP="$(find "$STOCK/libraries" -name '*.jar' | sort | tr '\n' ':')"
SERVER_JAR="$STOCK/versions/$MC/paper-$MC.jar"
BUILD="$KIT/build"
rm -rf "$BUILD"; mkdir -p "$BUILD"/{loadgen,plugin,tools}
"$JDK/javac" --release 25 -nowarn -d "$BUILD/loadgen" -cp "$SERVER_JAR:$LIBCP" $(find "$KIT/loadgen/src" -name '*.java')
"$JDK/jar" cf "$KIT/build/loadgen.jar" -C "$BUILD/loadgen" .
"$JDK/javac" --release 25 -nowarn -d "$BUILD/plugin" -cp "$LIBCP" $(find "$KIT/plugin/src" -name '*.java')
cp "$KIT/plugin/resources/plugin.yml" "$BUILD/plugin/"
"$JDK/jar" cf "$KIT/build/diffluence-bench-plugin.jar" -C "$BUILD/plugin" .
if compgen -G "$KIT/tools/src/*.java" >/dev/null; then
  "$JDK/javac" --release 25 -nowarn -d "$BUILD/tools" $(find "$KIT/tools/src" -name '*.java')
fi
if [[ -d "$KIT/parity/src" ]]; then  # Difflux parity counters (redstone-parity.sh, farm-parity.sh)
  mkdir -p "$BUILD/parity" "$KIT/build/parity-plugins"
  "$JDK/javac" --release 25 -nowarn -d "$BUILD/parity" -cp "$LIBCP" $(find "$KIT/parity/src" -name '*.java')
  cp "$KIT/parity/resources/plugin.yml" "$BUILD/parity/"
  "$JDK/jar" cf "$KIT/build/parity-plugins/difflux-parity.jar" -C "$BUILD/parity" .
fi
if [[ -d "$KIT/timing/src" ]]; then  # per-tick timing rigs (timing-parity.sh)
  mkdir -p "$BUILD/timing" "$KIT/build/timing-plugins"
  "$JDK/javac" --release 25 -nowarn -d "$BUILD/timing" -cp "$LIBCP" $(find "$KIT/timing/src" -name '*.java')
  cp "$KIT/timing/resources/plugin.yml" "$BUILD/timing/"
  "$JDK/jar" cf "$KIT/build/timing-plugins/difflux-timing.jar" -C "$BUILD/timing" .
fi
echo "built: $KIT/build/loadgen.jar $KIT/build/diffluence-bench-plugin.jar"
