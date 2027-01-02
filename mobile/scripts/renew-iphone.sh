#!/usr/bin/env bash
# Keeps a Tide signed with a free Apple ID opening past its seven days, with Apple's own tools: signs the
# same copy again with a new profile and installs it over the old one, so songs and sign-in stay.
# With --updates it also builds and installs newer versions of Tide, once their checks on GitHub have passed.
# Usage: renew-iphone.sh            renew if under four days are left, then update (what the background job runs)
#        renew-iphone.sh --now      renew whatever is left
#        renew-iphone.sh --status   what is on the iPhone, when it expires, what an update waits for, the last log lines
#        renew-iphone.sh --updates | --no-updates   turn updates on or off; renewing goes on either way
#        renew-iphone.sh --setup <Tide.app> <iPhone UDID> [commit]   keep this copy fresh from now on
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
# Updates: merged commits of this branch only. The checkout is the job's own, in a path without spaces for Xcode's sake.
repo=yotam1001/tide-music branch=feat/mobile checks=mobile-ios.yml
cache="$HOME/Library/Caches/$label"
# The background job starts without Homebrew's folders.
PATH="$PATH:/opt/homebrew/bin:/usr/local/bin"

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
  rm -rf "$home" "$cache"
  echo "Tide is no longer renewed by itself. The copy on the iPhone stays until it expires."
}

setup() {
  local app="$1" device="$2" commit="$3" bundle team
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
  printf '%s\n' "$commit" >"$home/commit"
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
  # Every half hour, and after waking if that was missed: the iPhone may be near for a short time only.
  cat >"$plist" <<END
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>Label</key><string>$label</string>
	<key>ProgramArguments</key><array><string>/bin/bash</string><string>$home/renew.sh</string></array>
	<key>StartInterval</key><integer>1800</integer>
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
  rm -rf "$work" "$home/lock"
}

# One run at a time. A lock whose owner is gone belongs to a run that died.
begin() {
  local owner
  if ! mkdir "$home/lock" 2>/dev/null; then
    owner=$(cat "$home/lock/pid" 2>/dev/null)
    if [ -z "$owner" ] && [ -z "$(find "$home/lock" -maxdepth 0 -mmin +60)" ] ||
      [ -n "$owner" ] && ps -p "$owner" -o command= | grep -q renew; then echo "Another renewal or update is running."; exit 0; fi
    rm -rf "$home/lock"
    mkdir "$home/lock" 2>/dev/null || exit 0
  fi
  echo $$ >"$home/lock/pid"
  work=$(mktemp -d "${TMPDIR:-/tmp}/tide-renew.XXXXXX") renewed=
  trap cleanup EXIT
  trap 'exit 1' INT TERM HUP
}

# Whether the iPhone answers and still has Tide. Otherwise $why says what is wrong; 2 means Tide was deleted.
reach() {
  local list="$work/devices.json" state= i=0 id
  xcrun devicectl list devices --quiet --json-output "$list" >/dev/null 2>&1
  while id=$(value "result.devices.$i.hardwareProperties.udid" "$list") || value "result.devices.$i.identifier" "$list" >/dev/null; do
    if [ "$id" = "$device" ]; then state=$(value "result.devices.$i.connectionProperties.tunnelState" "$list"); fi
    i=$((i + 1))
  done
  why="The iPhone is not reachable by cable or Wi-Fi"
  if [ -z "$state" ] || [ "$state" = unavailable ]; then return 1; fi
  why="The iPhone did not answer. Unlock it once"
  xcrun devicectl device info apps --device "$device" --bundle-id "$bundle" --timeout 60 --quiet \
    --json-output "$work/apps.json" >/dev/null 2>&1 || return 1
  why="Tide was removed from the iPhone, so there is nothing to renew"
  [ -n "$(value result.apps.0.bundleIdentifier "$work/apps.json")" ] || return 2
}

# Signs the Tide in $1 with the profile and the certificate of the app in $2.
sign() {
  local app="$1" like="$2" signer nested
  codesign -d --entitlements - --xml "$app" >"$work/entitlements.plist" 2>/dev/null &&
    cp "$like/embedded.mobileprovision" "$app/embedded.mobileprovision" &&
    (cd "$work" && codesign -d --extract-certificates "$like" 2>/dev/null) || return 1
  signer=$(openssl x509 -inform DER -in "$work/codesign0" -noout -fingerprint -sha1 | sed 's/.*=//; s/://g')
  for nested in "$app/Frameworks"/*; do
    [ -e "$nested" ] || continue
    codesign --force --sign "$signer" "$nested" >/dev/null 2>&1 || return 1
  done
  codesign --force --sign "$signer" --entitlements "$work/entitlements.plist" "$app" >/dev/null 2>&1 &&
    codesign --verify --deep --strict "$app" >/dev/null 2>&1
}

# Installs the Tide in $1 over the one on the iPhone; then that is the copy to keep.
put() {
  rm -rf "$home/new.app" "$home/old.app"
  cp -R "$1" "$home/new.app" || return 1
  local try done=
  # A locked iPhone may drop the connection while the app is on its way.
  for try in 1 2 3; do
    xcrun devicectl device install app --device "$device" --timeout 300 "$1" >"$work/install.log" 2>&1 && done=1 && break
    sleep 10
  done
  [ -n "$done" ] || { rm -rf "$home/new.app"; return 1; }
  mv "$home/Tide.app" "$home/old.app" && mv "$home/new.app" "$home/Tide.app"
  rm -rf "$home/old.app" "$home/warned"
}

renew() {
  local force="$1" device team bundle why fresh new_expiry found i dir file
  device=$(cat "$home/device"); team=$(cat "$home/team"); bundle=$(cat "$home/bundle")
  expires=$(expiry "$home/Tide.app/embedded.mobileprovision") || { say "The kept copy has no readable profile"; exit 1; }
  left=$((expires - $(date +%s)))
  if [ -z "$force" ] && [ "$left" -ge $((4 * day)) ]; then exit 0; fi
  begin

  # On battery there is time to wait for a charger, until there isn't.
  if [ -z "$force" ] && [ "$left" -ge $((2 * day)) ] && pmset -g batt | grep -q "Battery Power"; then
    give_up "Waiting for the charger"
  fi
  [ "$(df -k "$home" | awk 'NR == 2 {print $4}')" -ge 2000000 ] || give_up "This Mac has under 2 GB free"

  reach
  case $? in 1) give_up "$why" ;; 2) say "$why"; exit 0 ;; esac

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
  cp -R "$home/Tide.app" "$work/Tide.app" && sign "$work/Tide.app" "$fresh" || give_up "Could not sign the new copy" 1
  put "$work/Tide.app" || give_up "The iPhone refused the new copy. Keep it unlocked and near this Mac" 1
  renewed=1
  say "Renewed until $(date -r "$new_expiry" '+%Y-%m-%d %H:%M')"
}

# Updates

short() { printf %.7s "$1"; }
version() { echo "Tide $(value CFBundleShortVersionString "$1/Info.plist") ($(short "${2:-unknown}"))"; }
# What an update waits for is shown by --status. It is no news, so it is neither logged nor notified.
hold() { echo "$1"; echo "$1" >"$home/waiting"; exit 0; }
# Remembers when a run of failures began. Only --status tells, until something works again.
failing() { [ -f "$home/failing" ] || date '+%Y-%m-%d %H:%M' >"$home/failing"; }
source_git() { GIT_TERMINAL_PROMPT=0 GIT_HTTP_LOW_SPEED_LIMIT=1000 GIT_HTTP_LOW_SPEED_TIME=60 git -C "$cache/source" "$@" 2>/dev/null; }

# Sets $next to the newest commit of the branch whose checks passed. Empty when there is none; fails when offline.
newest() {
  local runs="$work/runs.json" i=0 sha seen=
  next=
  curl -fsS -m 60 -o "$runs" "https://api.github.com/repos/$repo/actions/workflows/$checks/runs?branch=$branch&per_page=30" 2>/dev/null || return 1
  mkdir -p "$cache/source" && source_git init -q && source_git config remote.origin.url "https://github.com/$repo.git" &&
    source_git fetch -q --filter=blob:none --no-tags origin "+refs/heads/$branch:refs/remotes/origin/$branch" || return 1
  while sha=$(value "workflow_runs.$i.head_sha" "$runs"); do
    i=$((i + 1))
    # The last run of a commit is the one that counts.
    case "$seen" in *"$sha"*) continue ;; esac
    seen="$seen $sha"
    [ "$(value "workflow_runs.$((i - 1)).conclusion" "$runs")" = success ] || continue
    # A fork may name its branch the same. Only what is in this branch counts.
    source_git merge-base --is-ancestor "$sha" "refs/remotes/origin/$branch" || continue
    if [ -z "$next" ] || newer "$sha" "$next"; then next=$sha; fi
  done
  return 0
}

# Whether commit $1 comes after $2. Anything comes after a copy of unknown origin.
newer() {
  [ -n "$2" ] || return 0
  [ "$1" != "$2" ] && source_git merge-base --is-ancestor "$2" "$1"
}

build() {
  local app="$cache/source/mobile/iosApp/build/Build/Products/Release-iphoneos/Tide.app" tried
  tried=$(cat "$home/failed" 2>/dev/null)
  # One that failed gets another chance later; a newer one does not have to wait for that.
  if [ "${tried%% *}" = "$next" ] && [ $(($(date +%s) - ${tried##* })) -lt $((day / 4)) ]; then
    why="$(short "$next") could not be built. It is tried again every few hours"; return 1
  fi
  why="$(short "$next") waits for the charger"
  if pmset -g batt | grep -q "Battery Power"; then return 1; fi
  why="$(short "$next") waits for 8 GB of free space on this Mac"
  [ "$(df -k "$home" | awk 'NR == 2 {print $4}')" -ge 8000000 ] || return 1
  echo "$(short "$next") is being built" >"$home/waiting"
  # Two hours at most, so that a stuck build can't hold up the renewal.
  if source_git checkout -q --force --detach "$next" && source_git clean -qfd && rm -rf "$app" &&
    (cd "$cache/source/mobile/iosApp" && xcodegen --quiet &&
      GRADLE_OPTS=-Dorg.gradle.daemon=false nice perl -e 'alarm shift; exec @ARGV' 7200 \
        xcodebuild -quiet -project Tide.xcodeproj -scheme Tide -configuration Release \
        -destination generic/platform=iOS -derivedDataPath build -allowProvisioningUpdates \
        DEVELOPMENT_TEAM="$team" TIDE_BUNDLE_ID="$bundle" TIDE_CARPLAY=NO build) >"$work/build.log" 2>&1 &&
    codesign --verify --deep --strict "$app" >/dev/null 2>&1 && expiry "$app/embedded.mobileprovision" >/dev/null; then
    rm -rf "$home/ready"
    mkdir "$home/ready" && cp -R "$app" "$home/ready/Tide.app" && echo "$next" >"$home/ready/commit" && rm -f "$home/failed" "$home/failing" && why= && return 0
  fi
  # Xcode mentions the lock screen even when it could build, so only together with a missing profile is it the reason.
  if grep -q "User interaction is not allowed" "$work/build.log" && grep -q "No Account\|No profiles for" "$work/build.log"; then
    why="$(short "$next") waits until this Mac is unlocked"; return 1
  fi
  [ "${tried%% *}" = "$next" ] || say "Could not build $(short "$next"): $(grep -m1 'error:' "$work/build.log" | sed 's/.*error: //' | cut -c1-160)"
  echo "$next $(date +%s)" >"$home/failed"
  failing
  why="$(short "$next") could not be built. It is tried again every few hours"
  return 1
}

# Whether Tide on the iPhone is closed or doing nothing. Returns 1 while it is busy, and 2 when that can't be told.
idle() {
  local id used try
  xcrun devicectl device info processes --device "$device" --timeout 60 >"$work/running" 2>/dev/null && [ -s "$work/running" ] || return 2
  id=$(awk '/\/Tide\.app\/Tide/ {print $1; exit}' "$work/running")
  [ -n "$id" ] || return 0
  # Over Wi-Fi a locked iPhone often doesn't answer the first time.
  for try in 1 2 3 4 5; do used=$(look "$id" "$try") && break; used=; sleep 5; done
  [ -n "$used" ] || return 2
  # Being watched wakes even a sleeping app a little: about 35 ms of this. Playing with the screen locked uses several hundred.
  [ "$used" -ge 0 ] && [ "$used" -lt 80000000 ]
}

# Nanoseconds of processor time process $1 uses during most of a minute. One recording, since a locked iPhone that
# answered once is often asleep again when it is asked a second time.
look() {
  local trace="$work/use-$2.trace"
  perl -e 'alarm shift; exec @ARGV' 180 xcrun xctrace record --template "Activity Monitor" --device "$device" --attach "$1" \
    --time-limit 60s --output "$trace" >/dev/null 2>&1
  xcrun xctrace export --input "$trace" --xpath '/trace-toc/run/data/table[@schema="sysmon-process"]' >"$work/use.xml" 2>/dev/null
  xcrun python3 - "$work/use.xml" "$1" <<'END' 2>/dev/null
import sys, xml.etree.ElementTree as tree
root = tree.parse(sys.argv[1]).getroot()
ids = {e.get("id"): e for e in root.iter() if e.get("id")}
names = [e.text for e in root.iter("mnemonic")]
seen = []
for row in root.iter("row"):
    cell = dict(zip(names, (ids[e.get("ref")] if e.get("ref") else e for e in row)))
    if "(%s)" % sys.argv[2] in (cell["process"].get("fmt") or ""):
        seen.append(sum(int(cell[n].text) for n in ("cpu-total-user", "cpu-total-system")))
# One reading a second. Too few prove nothing, and the first ones are the start of the recording itself.
if len(seen) < 50: sys.exit(1)
print(seen[-1] - seen[5])
END
}

update() {
  local device team bundle next why have ready app
  [ -f "$home/updates" ] || exit 0
  begin
  device=$(cat "$home/device"); team=$(cat "$home/team"); bundle=$(cat "$home/bundle")
  have=$(cat "$home/commit" 2>/dev/null) why=
  if newest; then
    date '+%Y-%m-%d %H:%M' >"$home/checked"
    ready=$(cat "$home/ready/commit" 2>/dev/null)
    if [ -n "$next" ] && newer "$next" "$have"; then
      if [ -z "$ready" ] || newer "$next" "$ready"; then build; fi
    elif [ -n "$next" ] && [ "$next" != "$have" ] && ! newer "$have" "$next"; then
      why="The installed build is not in $branch, so updates wait until it is"
    fi
  else
    why="GitHub could not be asked for updates"
  fi

  ready=$(cat "$home/ready/commit" 2>/dev/null)
  # Something newer may have been installed by hand since.
  if [ -n "$ready" ] && ! newer "$ready" "$have"; then rm -rf "$home/ready"; ready=; fi
  if [ -z "$ready" ]; then
    [ -z "$why" ] || hold "$why"
    rm -f "$home/waiting"; echo "No newer Tide has passed its checks."; exit 0
  fi
  reach || hold "$(short "$ready") is ready. $why"
  idle
  case $? in
    1) hold "$(short "$ready") is ready and waits until Tide isn't playing on the iPhone" ;;
    2) hold "$(short "$ready") is ready. The iPhone did not say whether Tide is playing" ;;
  esac
  app="$work/Tide.app"
  cp -R "$home/ready/Tide.app" "$app" || hold "$(short "$ready") is ready, but could not be copied"
  # A renewal since the build has brought a later profile, which the update must not undo.
  if [ "$(expiry "$app/embedded.mobileprovision")" -lt "$(expiry "$home/Tide.app/embedded.mobileprovision")" ]; then
    sign "$app" "$home/Tide.app" || hold "$(short "$ready") is ready, but could not be signed"
  fi
  put "$app" || { failing; hold "$(short "$ready") is ready, but the iPhone refused it. It is tried again"; }
  echo "$ready" >"$home/commit"
  rm -rf "$home/ready" "$home/waiting" "$home/failing"
  # The next run is by the script that belongs to this version. The one running now keeps its own file.
  if source_git show "$ready:mobile/scripts/renew-iphone.sh" >"$home/renew.sh.new" && head -1 "$home/renew.sh.new" | grep -q "^#!.*bash" && bash -n "$home/renew.sh.new" 2>/dev/null; then
    chmod 700 "$home/renew.sh.new" && mv "$home/renew.sh.new" "$home/renew.sh"
  fi
  rm -f "$home/renew.sh.new"
  say "Updated to $(version "$home/Tide.app" "$ready")"
}

kept() { [ -d "$home/Tide.app" ] || { echo "Nothing to renew. Set it up with install-iphone.sh --keep-fresh."; exit "$1"; }; }

case "${1:-}" in
  # Each in its own shell, so that neither can stop the other.
  "") kept 0; (renew ""); result=$?; (update) || result=$?; exit $result ;;
  --now) kept 0; renew 1 ;;
  --updates) kept 1; touch "$home/updates"; echo "Newer versions of Tide install by themselves once their checks have passed." ;;
  --no-updates)
    rm -rf "$home/updates" "$home/ready" "$home/waiting" "$home/failed" "$home/failing" "$home/checked" "$cache"
    echo "Tide stays at this version. It is still renewed if that is turned on." ;;
  --setup)
    [ $# -eq 3 ] || [ $# -eq 4 ] || { echo "Usage: renew-iphone.sh --setup <Tide.app> <iPhone UDID> [commit]"; exit 2; }
    setup "$2" "$3" "${4:-}" ;;
  --kept) [ -n "${2:-}" ] && [ -d "$home/Tide.app" ] && [ "$(cat "$home/device" 2>/dev/null)" = "$2" ] ;;
  --stop) stop ;;
  --status)
    [ -d "$home/Tide.app" ] || { echo "Tide is not being renewed by itself."; exit 0; }
    version "$home/Tide.app" "$(cat "$home/commit" 2>/dev/null)"
    echo "Expires $(date -r "$(expiry "$home/Tide.app/embedded.mobileprovision")" '+%Y-%m-%d %H:%M')"
    if [ -f "$home/updates" ]; then
      echo "Updates are on, last checked $(cat "$home/checked" 2>/dev/null || echo never)"
      if [ -f "$home/failing" ]; then echo "Updates have been failing since $(cat "$home/failing")"; fi
      if [ -f "$home/waiting" ]; then echo "Update: $(cat "$home/waiting")"; fi
    else
      echo "Updates are off"
    fi
    tail -5 "$log" 2>/dev/null ;;
  *) echo "Usage: renew-iphone.sh [--now | --status | --updates | --no-updates | --kept <iPhone UDID> | --setup <Tide.app> <iPhone UDID> [commit] | --stop]"; exit 2 ;;
esac
