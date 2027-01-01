#!/bin/bash
# JVM engine tests (no Android SDK needed, JDK 17 only).
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/workspace/android-build/jdk-17.0.21+9" ]; then
  JAVA_HOME="$HOME/workspace/android-build/jdk-17.0.21+9"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -d "$OUT" \
  app/src/main/java/com/sepehr/prism/core/*.java \
  app/src/main/java/com/sepehr/prism/engine/*.java \
  app/src/main/java/com/sepehr/prism/proto/*.java \
  app/src/main/java/com/sepehr/prism/media/*.java \
  app/src/main/java/com/sepehr/prism/data/Models.java \
  app/src/main/java/com/sepehr/prism/send/LocalSend.java \
  app/src/main/java/com/sepehr/prism/util/Format.java \
  app/src/main/java/com/sepehr/prism/service/ResumeControl.java \
  tests/EngineTest.java tests/Phase2Test.java tests/Phase3Test.java tests/Phase4Test.java tests/Phase5Test.java tests/AllLinksTest.java tests/QaTest.java tests/PauseResumeTest.java tests/NotificationTest.java tests/V130Test.java
java ${JAVA_OPTS:-} -cp "$OUT" EngineTest
java ${JAVA_OPTS:-} -cp "$OUT" Phase2Test
java ${JAVA_OPTS:-} -cp "$OUT" Phase3Test
java ${JAVA_OPTS:-} -cp "$OUT" Phase4Test
java ${JAVA_OPTS:-} -cp "$OUT" Phase5Test
java ${JAVA_OPTS:-} -cp "$OUT" AllLinksTest
java ${JAVA_OPTS:-} -cp "$OUT" QaTest
java ${JAVA_OPTS:-} -cp "$OUT" PauseResumeTest
java ${JAVA_OPTS:-} -cp "$OUT" NotificationTest
java ${JAVA_OPTS:-} -cp "$OUT" V130Test
