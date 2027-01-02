#!/usr/bin/env bash
# Plays the first crossfade of a fresh process many times, leaving out one thing at a time. Usage: play.sh <set> <logs>
set -u
L="$2"; mkdir -p "$L"; chmod +x k/test.kexe; K="$PWD/k/test.kexe"
phone="${PHONE:-$(xcrun simctl list devices available | sed -nE 's/^ +iPhone.*\(([0-9A-F-]{36})\).*/\1/p' | tail -1)}"
xcrun simctl bootstatus "$phone" -b >/dev/null; xcrun simctl list devices booted
T=tide.player.IosPlaybackTest; F="$T.next_song*:$T.a_length_read_twice_still_crossfades"
play() { # round name
  local out="$L/$2-$1.txt" mark="/tmp/mark-$2-$1" from; from=$(date "+%Y-%m-%d %H:%M:%S")
  SIMCTL_CHILD_OFF="$2" SIMCTL_CHILD_MARK="$mark" xcrun simctl spawn "$phone" "$K" "--ktest_filter=$F" >"$out" 2>&1 &
  local job=$!
  if [ "$2" = SAMPLE ]; then
    while kill -0 $job 2>/dev/null && [ ! -f "$mark" ]; do sleep .05; done
    sample "$(pgrep -f 'test.kexe --ktest' | tail -1)" 3 1 -file "$L/sample-$1.txt" >/dev/null 2>&1
  fi
  wait $job
  echo "RESULT $2 $(grep -oE 'clock still.*' "$out")"; grep HELD "$out" | sort | uniq -c | sort -rn | head -4
  if [ "$2" = LOG ]; then xcrun simctl spawn "$phone" log show --info --debug --start "$from" --style compact --predicate 'subsystem BEGINSWITH "com.apple.core" OR subsystem CONTAINS "media" OR subsystem CONTAINS "avf" OR subsystem CONTAINS "udio" OR process == "test.kexe"' >"$L/log-$1.txt" 2>&1; fi
}
case $1 in
  one) arms="NONE ALL RANGES VOLUME HEAD" ;;
  two) arms="NONE SHOWN SESSION OFTEN LEAVING" ;;
  three) arms="SAMPLE LOG REMOTE HURRY,BUFFER,PITCH,AIRPLAY" ;;
esac
for k in $(seq 1 "${ROUNDS:-9}"); do for a in $arms; do play "$k" "$a"; done; done
