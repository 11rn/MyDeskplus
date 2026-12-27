#!/bin/bash
# Compile PairingCode.kt + its JVM test with the offline
# Kotlin compiler from the Gradle cache and run it.
set -e
cd "$(dirname "$0")/.."
JAVA=~/workspace/twindesk-build/jdk-17.0.21.1+2/bin/java
KOTLINC_JAR=$(find ~/workspace/twindesk-build/gradle-home \
  -name "kotlin-compiler-embeddable-*.jar" | head -1)
STDLIB_JAR=$(find ~/workspace/twindesk-build/gradle-home \
  -path "*kotlin-stdlib/2.0.20*" -name "kotlin-stdlib-2.0.20.jar" \
  | head -1)
COROUTINES_JAR=$(find ~/workspace/twindesk-build/gradle-home \
  -name "kotlinx-coroutines-core-jvm-*.jar" | head -1)
TROVE_JAR=$(find ~/workspace/twindesk-build/gradle-home \
  -name "trove4j-*.jar" | head -1)
ANNOTATIONS_JAR=$(find ~/workspace/twindesk-build/gradle-home \
  -name "annotations-13.0.jar" | head -1)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
"$JAVA" -cp "$KOTLINC_JAR:$STDLIB_JAR:$COROUTINES_JAR:$TROVE_JAR:$ANNOTATIONS_JAR" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -cp "$STDLIB_JAR" -d "$OUT" \
  app/src/main/java/com/rn/twindesk/ConnectTarget.kt \
  app/src/main/java/com/rn/twindesk/PairPayload.kt \
  app/src/main/java/com/rn/twindesk/PairingCode.kt \
  tests/TestPairingCode.kt
"$JAVA" -cp "$OUT:$STDLIB_JAR" \
  com.rn.twindesk.TestPairingCodeKt
