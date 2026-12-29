#!/bin/sh
# Canonical local check entrypoint for DevLoop and developers.
set -eu
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/share/jdk17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
cd "$(dirname "$0")/.."
./gradlew --no-daemon testProdDebugUnitTest
