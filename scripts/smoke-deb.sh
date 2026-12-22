#!/bin/bash
# Install a Tide .deb on a clean Debian or Ubuntu system, check it, open the
# window and remove it. Run as root in a disposable container or CI runner.
# Usage: smoke-deb.sh <package.deb> <output folder for the screenshot and log>
set -euo pipefail
package="$(readlink -f "$1")"
mkdir -p "$2"
output="$(readlink -f "$2")"
here="$(dirname "$(readlink -f "$0")")"
export DEBIAN_FRONTEND=noninteractive
work="$(mktemp -d)"
chmod 755 "$work"

apt-get update -qq

echo "== Install an older version, then upgrade over it"
dpkg-deb --raw-extract "$package" "$work/older"
sed -i 's/^Version: .*/Version: 0.0.1/' "$work/older/DEBIAN/control"
dpkg-deb --root-owner-group -Zgzip -z1 --build "$work/older" "$work/older.deb" > /dev/null
# Required dependencies only: whatever Tide needs must be listed in Depends.
apt-get install -y -qq --no-install-recommends "$work/older.deb" > /dev/null
test "$(dpkg-query -W -f '${Version}' tide-music)" = 0.0.1
apt-get install -y -qq --no-install-recommends "$package" > /dev/null
dpkg-query -W -f '${Package} ${Version} ${Status}\n' tide-music
test "$(dpkg-query -W -f '${Version}' tide-music)" = "$(dpkg-deb -f "$package" Version)"

echo "== Installed files"
test -z "$(dpkg --verify tide-music)"
loose="$(dpkg -L tide-music | xargs -d '\n' stat -c '%U:%G %A %n' | grep -E '^(root:root [^l].{4}w|root:root [^l].{7}w)' || true)"
foreign="$(dpkg -L tide-music | xargs -d '\n' stat -c '%U:%G %n' | grep -v '^root:root ' || true)"
test -z "$loose$foreign" || { printf 'Bad ownership or mode:\n%s\n%s\n' "$loose" "$foreign"; exit 1; }

# From here on Tide runs as an ordinary user, who cannot write to /usr.
useradd --create-home tide-smoke
install -m 644 "$here/verify_linux.py" "$work/verify_linux.py"
verify=(/usr/lib/tide-music/python/bin/python3 -B "$work/verify_linux.py" / --installed)
# Before any test tool is installed, and with the bundled Python, so nothing
# can hide a dependency the package forgot.
runuser -u tide-smoke -- env -i HOME=/home/tide-smoke PATH=/usr/bin:/bin \
    "${verify[@]}" --libraries-only

echo "== Open the window"
apt-get install -y -qq --no-install-recommends \
    xvfb xauth dbus dbus-x11 xdotool imagemagick desktop-file-utils procps > /dev/null
# Without -noreset, Xvfb resets when its last client leaves and drops a program
# that is just connecting, such as Tide opening right after the sign-in probe.
screen='-screen 0 1280x800x24 -noreset'
# The Jam check starts the UI toolkit, so the full check needs a display.
runuser -u tide-smoke -- env -i HOME=/home/tide-smoke PATH=/usr/bin:/bin \
    xvfb-run -a -s "$screen" "${verify[@]}"
desktop-file-validate /usr/share/applications/tide-music.desktop
cat > "$work/open.sh" <<'EOF'
set -eu
tide-login --probe
tide-music > "$HOME/tide.log" 2>&1 &
player=$!
for _ in $(seq 60); do
    kill -0 "$player" || { echo "Tide exited early"; exit 1; }
    window="$(xdotool search --onlyvisible --class tide-music 2>/dev/null | head -1 || true)"
    [ -z "$window" ] || break
    sleep 0.5
done
[ -n "$window" ] || { echo "Tide showed no window"; exit 1; }
sleep 5
kill -0 "$player"
import -window root "$HOME/tide.png"
dbus-send --session --print-reply --dest=org.freedesktop.DBus / \
    org.freedesktop.DBus.ListNames | grep -q org.mpris.MediaPlayer2.tide
# The package's own menu entry is used; none is written for the user.
test ! -e "$HOME/.local/share/applications/tide-music.desktop"
kill "$player"
wait "$player" || true
echo "PASS: Tide opened a window and its media controls"
EOF
status=0
runuser -u tide-smoke -- env -i HOME=/home/tide-smoke PATH=/usr/bin:/bin LANG=C.UTF-8 \
    xvfb-run -a -s "$screen" dbus-run-session -- sh "$work/open.sh" || status=$?
cp /home/tide-smoke/tide.log /home/tide-smoke/tide.png "$output/" 2>/dev/null || true
if [ "$status" != 0 ]; then
    cat /home/tide-smoke/tide.log || true
    exit "$status"
fi

echo "== Remove"
apt-get remove -y -qq tide-music > /dev/null
for left in /usr/bin/tide-music /usr/bin/tide-login /usr/lib/tide-music /usr/share/tide-music; do
    test ! -e "$left" || { echo "Left behind: $left"; exit 1; }
done
echo "PASS: install, upgrade, open and remove"
