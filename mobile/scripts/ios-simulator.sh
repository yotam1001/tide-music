#!/usr/bin/env bash
# Builds Tide for an iOS simulator, plays test tones through the audio engine, opens the app
# and takes a screenshot. Usage: mobile/scripts/ios-simulator.sh [screenshot.png]
set -eu
cd "$(dirname "$0")/.."
shot="${1:-iosApp/build/simulator.png}"
case "$shot" in /*) ;; *) shot="$PWD/$shot" ;; esac

phone=$(xcrun simctl list devices available | sed -nE 's/^ +iPhone.*\(([0-9A-F-]{36})\).*/\1/p' | tail -1)
if [ -z "$phone" ]; then
  echo "No iPhone simulator. Install one with: xcodebuild -downloadPlatform iOS" >&2
  exit 1
fi
xcrun simctl bootstatus "$phone" -b

# Run on the booted phone, not with Gradle's own runner: that has no audio service.
scripts/gradle.sh :shared:linkDebugTestIosSimulatorArm64
xcrun simctl spawn "$phone" "$PWD/shared/build/bin/iosSimulatorArm64/debugTest/test.kexe"

(cd iosApp && xcodegen --quiet)
xcodebuild -quiet -project iosApp/Tide.xcodeproj -scheme Tide -configuration Debug \
  -destination "id=$phone" -derivedDataPath iosApp/build build
xcrun simctl install "$phone" iosApp/build/Build/Products/Debug-iphonesimulator/Tide.app
xcrun simctl launch "$phone" com.tidemusic.mobile
sleep 10
if ! xcrun simctl spawn "$phone" launchctl list | grep -q com.tidemusic.mobile; then
  echo "Tide closed by itself after opening." >&2
  exit 1
fi
mkdir -p "$(dirname "$shot")"
xcrun simctl io "$phone" screenshot "$shot"
echo "Tide is open in the simulator. Screenshot: $shot"
