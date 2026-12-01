#!/usr/bin/env bash
# Builds dist/diffract-26.3-<version>.jar. Needs JDK 25, git and an internet connection the first time.
set -euo pipefail
cd "$(dirname "$0")"
unset BUILD_NUMBER # would change the name of the built jar
VERSION="${1:-$(sed -n 's/.*VERSION = "\(.*\)".*/\1/p' leaf-server/src/main/java/diffract/DiffractVersion.java)}"
./gradlew applyAllPatches
./gradlew createPaperclipJar # never in the same run as applyAllPatches
mkdir -p dist
cp leaf-server/build/libs/leaf-paperclip-*.jar "dist/diffract-26.3-$VERSION.jar"
cp start.sh dist/
( cd dist && sha256sum "diffract-26.3-$VERSION.jar" start.sh > SHA256SUMS && cat SHA256SUMS )
