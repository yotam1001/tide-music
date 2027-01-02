#!/usr/bin/env bash
# Builds Tide, signs it with your own (free) Apple ID and installs it on a connected iPhone.
# Usage: mobile/scripts/install-iphone.sh [--build-only | --keep-fresh | --updates | --no-updates | --stop-keeping]
#   --keep-fresh    also renew it by itself from now on, before the seven days of a free Apple ID are over
#   --updates       the same, and install newer versions of Tide by itself once their checks have passed
#   --no-updates    stay at this version from now on; installs nothing now
#   --stop-keeping  end that; the copy on the iPhone stays
# Optional: TIDE_TEAM=<team id>, TIDE_BUNDLE_ID=<unique id>, TIDE_DEVICE=<iPhone UDID>.
# TIDE_CARPLAY=YES adds Tide's own CarPlay screens; it needs a paid account with Apple's CarPlay approval.
# Written for the bash 3.2 that comes with macOS.
set -eu
cd "$(dirname "$0")/.."

build_only= keep= updates=
case "${1:-}" in
  "") ;;
  --build-only) build_only=1 ;;
  --keep-fresh) keep=1 ;;
  --updates) keep=1 updates=1 ;;
  --no-updates) exec scripts/renew-iphone.sh --no-updates ;;
  --stop-keeping) exec scripts/renew-iphone.sh --stop ;;
  *) echo "Usage: install-iphone.sh [--build-only | --keep-fresh | --updates | --no-updates | --stop-keeping]"; exit 2 ;;
esac

missing=
need() { printf 'Missing: %s\n  %s\n' "$1" "$2"; missing=1; }

# Tools

if [ "$(uname)" != Darwin ]; then echo "Installing on an iPhone needs a Mac."; exit 1; fi
if ! xcodebuild -version >/dev/null 2>&1; then
  if [ -d /Applications/Xcode.app ]; then
    if [ -d /Applications/Xcode.app/Contents/Developer ] && \
      DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer xcodebuild -version >/dev/null 2>&1; then
      # Installed but not selected; use it for this run only.
      export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
    else
      need "Xcode setup" "Open Xcode once, accept the licence and let it install the iOS platform."
    fi
  else
    need "Xcode" "Install it free from the App Store, open it once and let it install the iOS platform."
  fi
fi
java_home=
for home in "${JAVA_HOME:-}" "$(/usr/libexec/java_home -v 21 2>/dev/null || true)" \
  /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
  /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
  if [ -x "$home/bin/java" ] && "$home/bin/java" -version 2>&1 | grep -q 'version "21'; then java_home="$home"; break; fi
done
if [ -n "$java_home" ]; then export JAVA_HOME="$java_home"; else need "Java 21" "Run: brew install openjdk@21"; fi
command -v xcodegen >/dev/null || need "XcodeGen" "Run: brew install xcodegen"
if [ -n "$missing" ]; then
  command -v brew >/dev/null || echo "The brew command comes from https://brew.sh"
  exit 1
fi
if ! xcodebuild -checkFirstLaunchStatus >/dev/null 2>&1; then
  echo "Xcode has not finished setting up. Open it once and accept what it asks, then run this again."
  exit 1
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/tide-iphone.XXXXXX")
trap 'rm -rf "$work"' EXIT

# The iPhone

value() { plutil -extract "$1" raw -o - "$2" 2>/dev/null || true; }

xcrun devicectl list devices --quiet --json-output "$work/devices.json" >/dev/null 2>&1 || true
device= name=
i=0
while [ -n "$(value "result.devices.$i.identifier" "$work/devices.json")" ]; do
  at="result.devices.$i"
  i=$((i + 1))
  [ "$(value "$at.hardwareProperties.platform" "$work/devices.json")" = iOS ] || continue
  udid=$(value "$at.hardwareProperties.udid" "$work/devices.json")
  if [ -n "${TIDE_DEVICE:-}" ] && [ "$udid" != "$TIDE_DEVICE" ]; then continue; fi
  # Phones paired once stay listed after they are unplugged.
  [ "$(value "$at.connectionProperties.tunnelState" "$work/devices.json")" != unavailable ] || continue
  device=$udid
  name=$(value "$at.deviceProperties.name" "$work/devices.json")
  break
done
if [ -z "$device" ]; then
  echo "No iPhone found. Connect it with a cable, unlock it and tap Trust, then run this again."
  exit 1
fi
# The list leaves Developer Mode out until something has talked to the phone.
xcrun devicectl device info details --device "$device" --quiet --json-output "$work/details.json" >/dev/null 2>&1 || true
developer=$(value result.deviceProperties.developerModeStatus "$work/details.json")
if [ "$developer" = disabled ]; then
  echo "Turn on Developer Mode on $name: Settings > Privacy & Security > Developer Mode."
  echo "The iPhone restarts; unlock it, confirm, then run this again."
  echo "If the setting is missing, open Xcode > Window > Devices and Simulators with the iPhone connected."
  exit 1
fi

# The signing team: the one given, or the one Xcode knows from your Apple ID

team="${TIDE_TEAM:-}"
if [ -z "$team" ]; then
  for key in IDEProvisioningTeamByIdentifier IDEProvisioningTeams; do
    defaults export com.apple.dt.Xcode - 2>/dev/null | plutil -extract "$key" xml1 -o "$work/teams.plist" - 2>/dev/null || continue
    team=$(sed -nE '/<key>teamID<\/key>/{n;s/.*<string>([A-Z0-9]{10})<\/string>.*/\1/p;}' "$work/teams.plist" | sort -u)
    [ -z "$team" ] || break
  done
fi
if [ -z "$team" ]; then
  echo "No signing team. In Xcode open Settings > Accounts, add your Apple ID (a free one is fine),"
  echo "then run this again. If it is already there, pass the team id: TIDE_TEAM=XXXXXXXXXX $0"
  exit 1
fi
if [ "$(printf '%s\n' "$team" | wc -l)" -gt 1 ]; then
  echo "More than one signing team. Choose one with TIDE_TEAM=<id>:"
  printf '%s\n' "$team"
  exit 1
fi
# An app id belongs to the first team that registers it, so each person's copy needs its own.
bundle="${TIDE_BUNDLE_ID:-com.tidemusic.mobile.$(printf %s "$team" | tr '[:upper:]' '[:lower:]')}"

# Build, sign, install

echo "Building Tide for $name. The first build takes a while."
(cd iosApp && xcodegen --quiet)
if ! xcodebuild -quiet -project iosApp/Tide.xcodeproj -scheme Tide -configuration Release \
  -destination "id=$device" -derivedDataPath iosApp/build \
  -allowProvisioningUpdates -allowProvisioningDeviceRegistration \
  DEVELOPMENT_TEAM="$team" TIDE_BUNDLE_ID="$bundle" TIDE_CARPLAY="${TIDE_CARPLAY:-NO}" build; then
  echo
  echo "The build failed; the reason is above. Common ones:"
  echo "  - \"No Account for Team\": sign in again in Xcode > Settings > Accounts."
  echo "  - The app id is not available: run again with TIDE_BUNDLE_ID=<something only you would use>."
  echo "  - A free Apple ID allows three sideloaded apps on a phone and ten app ids a week."
  exit 1
fi
app=iosApp/build/Build/Products/Release-iphoneos/Tide.app
codesign --verify --deep --strict "$app"
echo "Signed: $PWD/$app"
if [ -n "$build_only" ]; then exit 0; fi

if ! xcrun devicectl device install app --device "$device" "$app"; then
  echo "Could not install. Keep the iPhone unlocked and connected, and check Developer Mode."
  exit 1
fi
cat <<END

Tide is on $name.
First time only: on the iPhone open Settings > General > VPN & Device Management,
tap your Apple ID under Developer App, then Trust.
END
# Once kept fresh, a newer Tide has to be the one that is kept, or the next renewal would bring the old one back.
if [ -n "$keep" ] || scripts/renew-iphone.sh --kept "$device"; then
  scripts/renew-iphone.sh --setup "$app" "$device" "$(git rev-parse HEAD 2>/dev/null || true)"
  if [ -n "$updates" ]; then scripts/renew-iphone.sh --updates; fi
else
  echo "With a free Apple ID it opens for 7 days. Run this again to renew it, or once with --keep-fresh"
  echo "to have this Mac do it. Your songs and sign-in stay."
fi
