#!/usr/bin/env bash
# Builds Tide for an iOS simulator, plays test tones through the audio engine, then opens the app
# once and photographs Home and the player. Usage: mobile/scripts/ios-simulator.sh [folder]
set -eu
cd "$(dirname "$0")/.."
shots="${1:-iosApp/build/screens}"
mkdir -p "$shots"
shots=$(cd "$shots" && pwd)

phone=$(xcrun simctl list devices available | sed -nE 's/^ +iPhone.*\(([0-9A-F-]{36})\).*/\1/p' | tail -1)
if [ -z "$phone" ]; then
  echo "No iPhone simulator. Install one with: xcodebuild -downloadPlatform iOS" >&2
  exit 1
fi
# Everything is built before the phone starts: a new one is busy for minutes, and slowed a download until it broke.
scripts/gradle.sh :shared:linkDebugTestIosSimulatorArm64
(cd iosApp && xcodegen --quiet)
run() {
  xcodebuild -quiet -project iosApp/Tide.xcodeproj -scheme Tide -configuration Debug \
    -destination "id=$phone" -derivedDataPath iosApp/build "$@"
}
run build-for-testing

xcrun simctl bootstatus "$phone" -b
# It goes on tidying up after that, and the sound checks measure time.
for _ in $(seq 1 36); do
  awk -v load="$(sysctl -n vm.loadavg | awk '{print $2}')" -v cores="$(sysctl -n hw.ncpu)" 'BEGIN {exit !(load < cores)}' && break
  sleep 5
done

# Run on the booted phone, not with Gradle's own runner: that has no audio service.
xcrun simctl spawn "$phone" "$PWD/shared/build/bin/iosSimulatorArm64/debugTest/test.kexe"

xcrun simctl install "$phone" iosApp/build/Build/Products/Debug-iphonesimulator/Tide.app

# A song left paused last time: the player has something to show without playing anything.
player="$(xcrun simctl get_app_container "$phone" com.tidemusic.mobile data)/Library/Application Support/Tide/player"
mkdir -p "$player"
cover="$PWD/iosApp/Tide/Assets.xcassets/AppIcon.appiconset/AppIcon.png"
cat > "$player/queue.json" <<END
{"tracks":[{"videoId":"tide-test-1","title":"Evening tide","artist":"Tide","durationSeconds":214,"artworkUrl":"file://$cover"}],"contextTitle":"Tide"}
END
echo '{"index":0,"videoId":"tide-test-1","positionMs":61000}' > "$player/position.json"

TEST_RUNNER_TIDE_SHOTS="$shots" run test-without-building
echo "Screenshots: $shots"
