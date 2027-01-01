#!/usr/bin/env bash
# One Gradle build at a time on this PC: parallel builds run it out of memory.
# Usage: mobile/scripts/gradle.sh :shared:jvmTest
set -u
cd "$(dirname "$0")/.."
lock="${TMPDIR:-/tmp}/tide-gradle.lock"
until mkdir "$lock" 2>/dev/null; do
  owner=$(cat "$lock/pid" 2>/dev/null || true)
  if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then rm -f "$lock/pid"; rmdir "$lock" 2>/dev/null; fi
  sleep 2
done
echo $$ > "$lock/pid"
trap 'rm -f "$lock/pid"; rmdir "$lock"' EXIT
if [ -d "C:/Program Files/Microsoft/jdk-21.0.11.10-hotspot" ]; then export JAVA_HOME="C:/Program Files/Microsoft/jdk-21.0.11.10-hotspot"; fi
./gradlew --console=plain -q "$@"
