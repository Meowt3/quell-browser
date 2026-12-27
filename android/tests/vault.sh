#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-21-openjdk}"
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
kotlinc src/org/quell/browser/passwords/Csv.kt tests/VaultTest.kt -include-runtime -d build/vault-test.jar
java -jar build/vault-test.jar
