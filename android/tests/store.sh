#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-21-openjdk}"
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
kotlinc src/org/quell/browser/net/StorePage.kt tests/StorePageTest.kt -include-runtime -d build/store-test.jar
java -jar build/store-test.jar
