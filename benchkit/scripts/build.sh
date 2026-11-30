#!/usr/bin/env bash
# Build benchkit: loadgen (bot swarm) + bench plugin + JFR summarizer. Compiles against the stock
# Paper extraction in $BENCH_DATA/cache/stock (only vanilla protocol classes / Paper API are used).
set -euo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
JDK=/usr/lib/jvm/java-25-openjdk/bin
BENCH_DATA="${BENCH_DATA:-$KIT/data}"
MC="${MC:-26.3}"
STOCK="$BENCH_DATA/cache/stock"
LIBCP="$(find "$STOCK/libraries" -name '*.jar' | sort | tr '\n' ':')"
SERVER_JAR="$STOCK/versions/$MC/paper-$MC.jar"
BUILD="$KIT/build"
rm -rf "$BUILD"; mkdir -p "$BUILD"/{loadgen,plugin,tools}
"$JDK/javac" --release 25 -nowarn -d "$BUILD/loadgen" -cp "$SERVER_JAR:$LIBCP" $(find "$KIT/loadgen/src" -name '*.java')
"$JDK/jar" cf "$KIT/build/loadgen.jar" -C "$BUILD/loadgen" .
"$JDK/javac" --release 25 -nowarn -d "$BUILD/plugin" -cp "$LIBCP" $(find "$KIT/plugin/src" -name '*.java')
cp "$KIT/plugin/resources/plugin.yml" "$BUILD/plugin/"
"$JDK/jar" cf "$KIT/build/diffluence-bench-plugin.jar" -C "$BUILD/plugin" .
# Folia/Canvas variant: same classes, folia-supported plugin.yml
mkdir -p "$BUILD/plugin-folia" && cp -r "$BUILD/plugin/." "$BUILD/plugin-folia/"
printf 'folia-supported: true\n' >> "$BUILD/plugin-folia/plugin.yml"
"$JDK/jar" cf "$KIT/build/diffluence-bench-plugin-folia.jar" -C "$BUILD/plugin-folia" .
if compgen -G "$KIT/tools/src/*.java" >/dev/null; then
  "$JDK/javac" --release 25 -nowarn -d "$BUILD/tools" $(find "$KIT/tools/src" -name '*.java')
fi
if [[ -d "$KIT/parity/src" ]]; then  # Difflux parity counters (redstone-parity.sh, farm-parity.sh)
  mkdir -p "$BUILD/parity" "$KIT/build/parity-plugins"
  "$JDK/javac" --release 25 -nowarn -d "$BUILD/parity" -cp "$LIBCP" $(find "$KIT/parity/src" -name '*.java')
  cp "$KIT/parity/resources/plugin.yml" "$BUILD/parity/"
  "$JDK/jar" cf "$KIT/build/parity-plugins/difflux-parity.jar" -C "$BUILD/parity" .
fi
echo "built: $KIT/build/loadgen.jar $KIT/build/diffluence-bench-plugin.jar"
