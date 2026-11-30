#!/usr/bin/env bash
# Builds dist/diffract-26.3-<version>.jar. Needs JDK 25, git and an internet connection the first time.
set -euo pipefail
cd "$(dirname "$0")"
VERSION="${1:-dev}"
./gradlew applyAllPatches
./gradlew createPaperclipJar
mkdir -p dist
cp leaf-server/build/libs/leaf-paperclip-26.3.local-SNAPSHOT.jar "dist/diffract-26.3-$VERSION.jar"
ls -la "dist/diffract-26.3-$VERSION.jar"
