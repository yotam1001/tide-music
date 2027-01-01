#!/usr/bin/env bash
# Keeps a Tide signed with a free Apple ID opening past its seven days, with Apple's own tools: signs the
# same copy again with a new profile and installs it over the old one, so songs and sign-in stay.
# Usage: renew-iphone.sh            renew if under four days are left (what the background job runs)
#        renew-iphone.sh --now      renew whatever is left
#        renew-iphone.sh --status   when the copy on the iPhone expires, and the last log lines
#        renew-iphone.sh --setup <Tide.app> <iPhone UDID>   keep this copy fresh from now on
#        renew-iphone.sh --kept <iPhone UDID>   succeeds if that iPhone is being kept fresh
#        renew-iphone.sh --stop     remove the background job and everything it kept
# Never uninstalls Tide, and never puts it back on an iPhone it was deleted from.
# Written for the bash 3.2 that comes with macOS.
set -u
label=com.tidemusic.renew-iphone
home="$HOME/Library/Application Support/Tide iPhone renewal"
plist="$HOME/Library/LaunchAgents/$label.plist"
log="$home/renew.log"
day=86400

say() {
  echo "$1"
  [ -d "$home" ] || return 0
  # The same reason every few hours is one line, not a hundred.
  if [ "$(tail -1 "$log" 2>/dev/null | cut -c18-)" != "$1" ]; then
    { tail -199 "$log" 2>/dev/null; echo "$(date '+%Y-%m-%d %H:%M') $1"; } >"$log.new" && mv "$log.new" "$log"
  fi
}
value() { plutil -extract "$1" raw -o - "$2" 2>/dev/null; }
profile() { security cms -D -i "$1" 2>/dev/null; }
# Seconds since 1970 at which a profile expires.
expiry() {
  local when
  when=$(profile "$1" | plutil -extract ExpirationDate raw -o - - 2>/dev/null) || return 1
  date -j -u -f %Y-%m-%dT%H:%M:%SZ "$when" +%s 2>/dev/null
}

stop() {
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null
  rm -f "$plist"
  rm -rf "$home"
  echo "Tide is no longer renewed by itself. The copy on the iPhone stays until it expires."
}

setup() {
  local app="$1" device="$2" bundle team
  [ -f "$app/embedded.mobileprovision" ] || { echo "Not a signed Tide: $app"; exit 1; }
  if codesign -d --entitlements - --xml "$app" 2>/dev/null | grep -q developer.carplay; then
    echo "A build with Tide's own CarPlay screens is signed by hand, so it can't be renewed here."; exit 1
  fi
  bundle=$(value CFBundleIdentifier "$app/Info.plist")
  team=$(profile "$app/embedded.mobileprovision" | plutil -extract TeamIdentifier.0 raw -o - - 2>/dev/null)
  if [ -z "$bundle" ] || [ -z "$team" ]; then echo "Could not read who signed $app"; exit 1; fi
  umask 077
  mkdir -p "$home/stub" "$(dirname "$plist")"
  rm -rf "$home/new.app"
  cp -R "$app" "$home/new.app" && rm -rf "$home/Tide.app" && mv "$home/new.app" "$home/Tide.app" || exit 1
  cp "${BASH_SOURCE[0]}" "$home/renew.sh.new" && mv "$home/renew.sh.new" "$home/renew.sh" || exit 1
  printf '%s\n' "$device" >"$home/device"
  printf '%s\n' "$team" >"$home/team"
  printf '%s\n' "$bundle" >"$home/bundle"
  rm -f "$home/warned"
  # An empty app with Tide's id. Building it makes Xcode fetch a profile without building Tide again.
  echo 'int main(void) { return 0; }' >"$home/stub/main.c"
  cat >"$home/stub/project.yml" <<END
name: Stub
options: {deploymentTarget: {iOS: "15.0"}}
targets:
  Stub:
    type: application
    platform: iOS
    sources: [main.c]
    settings:
      base:
        PRODUCT_BUNDLE_IDENTIFIER: $bundle
        DEVELOPMENT_TEAM: $team
        CODE_SIGN_STYLE: Automatic
        GENERATE_INFOPLIST_FILE: true
        ARCHS: arm64
END
  (cd "$home/stub" && xcodegen --quiet) || exit 1
  # Every four hours, and after waking if that was missed.
  cat >"$plist" <<END
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>Label</key><string>$label</string>
	<key>ProgramArguments</key><array><string>/bin/bash</string><string>$home/renew.sh</string></array>
	<key>StartInterval</key><integer>14400</integer>
	<key>RunAtLoad</key><true/>
	<key>ProcessType</key><string>Background</string>
	<key>LowPriorityIO</key><true/>
</dict>
</plist>
END
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null
  launchctl bootstrap "gui/$(id -u)" "$plist" || { echo "macOS refused the background job."; exit 1; }
  echo "Tide will be renewed by itself while this Mac is on and can reach the iPhone by cable or Wi-Fi."
  echo "To stop: mobile/scripts/install-iphone.sh --stop-keeping"
}

# One notification per expiry date, and only when time is nearly up.
warn() {
  [ "$left" -lt $((2 * day)) ] || return 0
  [ "$(cat "$home/warned" 2>/dev/null)" != "$expires" ] || return 0
  osascript -e 'on run a' -e 'display notification (item 1 of a) with title "Tide on your iPhone"' -e 'end run' \
    "It stops opening soon and could not be renewed: $1" >/dev/null 2>&1 && echo "$expires" >"$home/warned"
}
give_up() { say "$1"; warn "$1"; exit "${2:-0}"; }

cleanup() {
  # A profile put aside comes back unless a newer one took its place.
  local old
  for old in "$work"/aside/*/*.mobileprovision; do
    [ -f "$old" ] || continue
    if [ -z "$renewed" ]; then mv "$old" "$(cat "$(dirname "$old")/from")/"; fi
  done
  rm -rf "$work"
  rmdir "$home/lock" 2>/dev/null
}

renew() {
  local force="$1" device team bundle list state fresh new_expiry signer nested found i dir file id
  [ -d "$home/Tide.app" ] || { echo "Nothing to renew. Set it up with install-iphone.sh --keep-fresh."; exit 0; }
  device=$(cat "$home/device"); team=$(cat "$home/team"); bundle=$(cat "$home/bundle")
  expires=$(expiry "$home/Tide.app/embedded.mobileprovision") || { say "The kept copy has no readable profile"; exit 1; }
  left=$((expires - $(date +%s)))
  if [ -z "$force" ] && [ "$left" -ge $((4 * day)) ]; then exit 0; fi

  # A lock older than an hour belongs to a run that died.
  find "$home/lock" -maxdepth 0 -mmin +60 -exec rmdir {} \; 2>/dev/null
  mkdir "$home/lock" 2>/dev/null || { echo "Another renewal is running."; exit 0; }
  work=$(mktemp -d "${TMPDIR:-/tmp}/tide-renew.XXXXXX") renewed=
  trap cleanup EXIT
  trap 'exit 1' INT TERM HUP

  # On battery there is time to wait for a charger, until there isn't.
  if [ -z "$force" ] && [ "$left" -ge $((2 * day)) ] && pmset -g batt | grep -q "Battery Power"; then
    give_up "Waiting for the charger"
  fi
  [ "$(df -k "$home" | awk 'NR == 2 {print $4}')" -ge 2000000 ] || give_up "This Mac has under 2 GB free"

  list="$work/devices.json" state=
  xcrun devicectl list devices --quiet --json-output "$list" >/dev/null 2>&1
  i=0
  while id=$(value "result.devices.$i.hardwareProperties.udid" "$list") || value "result.devices.$i.identifier" "$list" >/dev/null; do
    if [ "$id" = "$device" ]; then state=$(value "result.devices.$i.connectionProperties.tunnelState" "$list"); fi
    i=$((i + 1))
  done
  if [ -z "$state" ] || [ "$state" = unavailable ]; then give_up "The iPhone is not reachable by cable or Wi-Fi"; fi
  xcrun devicectl device info apps --device "$device" --bundle-id "$bundle" --timeout 60 --quiet \
    --json-output "$work/apps.json" >/dev/null 2>&1 || give_up "The iPhone did not answer. Unlock it once"
  if [ -z "$(value result.apps.0.bundleIdentifier "$work/apps.json")" ]; then
    say "Tide was removed from the iPhone, so there is nothing to renew"; exit 0
  fi

  # Installing closes Tide and would cut the music, so wait until it is closed, up to the last day.
  if [ -z "$force" ] && [ "$left" -ge $day ]; then
    xcrun devicectl device info processes --device "$device" --timeout 60 --quiet --json-output "$work/running.json" >/dev/null 2>&1
    if grep -q "Tide\.app" "$work/running.json" 2>/dev/null; then give_up "Waiting until Tide is closed on the iPhone"; fi
  fi

  # Xcode reuses a profile until it expires. Out of its sight, it has to ask Apple for a new one.
  i=0
  for dir in "$HOME/Library/Developer/Xcode/UserData/Provisioning Profiles" "$HOME/Library/MobileDevice/Provisioning Profiles"; do
    for file in "$dir"/*.mobileprovision; do
      [ -f "$file" ] || continue
      found=$(profile "$file" | plutil -extract Entitlements.application-identifier raw -o - - 2>/dev/null)
      [ "$found" = "$team.$bundle" ] || continue
      i=$((i + 1))
      mkdir -p "$work/aside/$i" && echo "$dir" >"$work/aside/$i/from" && mv "$file" "$work/aside/$i/"
    done
  done
  if ! xcodebuild -quiet -project "$home/stub/Stub.xcodeproj" -scheme Stub -configuration Release \
    -destination "id=$device" -derivedDataPath "$work/build" \
    -allowProvisioningUpdates -allowProvisioningDeviceRegistration build >"$work/build.log" 2>&1; then
    # Xcode can't read its stored sign-in while the Mac is locked, and then also reports that there is no account.
    if grep -q "User interaction is not allowed" "$work/build.log"; then give_up "Waiting until this Mac is unlocked"; fi
    if grep -qi "No Account\|sign in\|session has expired" "$work/build.log"; then
      give_up "Xcode needs your Apple ID again, in Settings > Accounts" 1
    fi
    give_up "Apple gave no new profile: $(grep -m1 'error:' "$work/build.log" | sed 's/.*error: //' | cut -c1-160)" 1
  fi
  fresh="$work/build/Build/Products/Release-iphoneos/Stub.app"
  new_expiry=$(expiry "$fresh/embedded.mobileprovision") || give_up "The new profile is unreadable" 1
  [ "$new_expiry" -gt $((expires + day / 2)) ] || [ -n "$force" ] && [ "$new_expiry" -gt "$expires" ] ||
    give_up "Apple returned a profile that lasts no longer" 1

  # The same Tide with the new profile, signed as Xcode just signed the empty app.
  cp -R "$home/Tide.app" "$work/Tide.app" &&
    cp "$fresh/embedded.mobileprovision" "$work/Tide.app/embedded.mobileprovision" &&
    codesign -d --entitlements - --xml "$home/Tide.app" >"$work/entitlements.plist" 2>/dev/null &&
    (cd "$work" && codesign -d --extract-certificates "$fresh" 2>/dev/null) || give_up "Could not prepare the new copy" 1
  signer=$(openssl x509 -inform DER -in "$work/codesign0" -noout -fingerprint -sha1 | sed 's/.*=//; s/://g')
  for nested in "$work/Tide.app/Frameworks"/*; do
    [ -e "$nested" ] || continue
    codesign --force --sign "$signer" "$nested" >/dev/null 2>&1 || give_up "Could not sign the new copy" 1
  done
  codesign --force --sign "$signer" --entitlements "$work/entitlements.plist" "$work/Tide.app" >/dev/null 2>&1 &&
    codesign --verify --deep --strict "$work/Tide.app" >/dev/null 2>&1 || give_up "Could not sign the new copy" 1

  xcrun devicectl device install app --device "$device" --timeout 300 "$work/Tide.app" >"$work/install.log" 2>&1 ||
    give_up "The iPhone refused the new copy. Keep it unlocked and near this Mac" 1
  renewed=1
  rm -rf "$home/old.app"
  cp -R "$work/Tide.app" "$home/new.app" && mv "$home/Tide.app" "$home/old.app" && mv "$home/new.app" "$home/Tide.app"
  rm -rf "$home/old.app" "$home/warned"
  say "Renewed until $(date -r "$new_expiry" '+%Y-%m-%d %H:%M')"
}

case "${1:-}" in
  "") renew "" ;;
  --now) renew 1 ;;
  --setup) [ $# -eq 3 ] || { echo "Usage: renew-iphone.sh --setup <Tide.app> <iPhone UDID>"; exit 2; }; setup "$2" "$3" ;;
  --kept) [ -n "${2:-}" ] && [ -d "$home/Tide.app" ] && [ "$(cat "$home/device" 2>/dev/null)" = "$2" ] ;;
  --stop) stop ;;
  --status)
    [ -d "$home/Tide.app" ] || { echo "Tide is not being renewed by itself."; exit 0; }
    echo "Expires $(date -r "$(expiry "$home/Tide.app/embedded.mobileprovision")" '+%Y-%m-%d %H:%M')"
    tail -5 "$log" 2>/dev/null ;;
  *) echo "Usage: renew-iphone.sh [--now | --status | --kept <iPhone UDID> | --setup <Tide.app> <iPhone UDID> | --stop]"; exit 2 ;;
esac
