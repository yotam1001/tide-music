#!/usr/bin/env bash
# Plays the first crossfade of a fresh process many times, leaving out one thing at a time. Usage: play.sh <set> <logs>
# E:x is Tide's player without x after the gapless test, A:x without that test, B:x bare players with x. +H keeps the Mac's audio log.
set -u
L="$2"; mkdir -p "$L"; chmod +x k/test.kexe; K="$PWD/k/test.kexe"
phone="${PHONE:-$(xcrun simctl list devices available | sed -nE 's/^ +iPhone.*\(([0-9A-F-]{36})\).*/\1/p' | tail -1)}"
xcrun simctl bootstatus "$phone" -b >/dev/null; xcrun simctl list devices booted
T=tide.player.IosPlaybackTest
play() { # round arm
  local arm="${2%+H}" n="${2//[:,+]/_}-$1" off="" with="" f from; from=$(date "+%Y-%m-%d %H:%M:%S")
  case "$arm" in
    E:*) off="${arm#E:}"; f="$T.next_song*:$T.a_length_read_twice_still_crossfades" ;;
    A:*) off="${arm#A:}"; f="$T.a_length_read_twice_still_crossfades" ;;
    B:*) with="${arm#B:}"; f="tide.player.StallProbe.bare_with" ;;
  esac
  SIMCTL_CHILD_OFF="$off" SIMCTL_CHILD_WITH="$with" xcrun simctl spawn "$phone" "$K" "--ktest_filter=$f" >"$L/out-$n.txt" 2>&1
  echo "RESULT $2 $(grep -oE 'clock still.*' "$L/out-$n.txt" || echo "NO ANSWER")"
  if [ "$2" != "$arm" ]; then
    log show --info --debug --start "$from" --style compact --predicate 'process == "coreaudiod" OR process == "test.kexe" AND subsystem == "com.apple.coreaudio"' >"$L/mac-$n.txt" 2>&1
    xcrun simctl spawn "$phone" log show --info --debug --start "$from" --style compact --predicate 'process == "test.kexe" AND (subsystem == "com.apple.coreaudio" OR subsystem == "com.apple.coremedia")' >"$L/phone-$n.txt" 2>&1
  fi
}
case $1 in
  one) arms="E:+H B:+H B:EVERY+H" ;;
  two) arms="E: E:END E:ITEMOBS E:EARLY" ;;
  three) arms="A: B:EVERY B:GAP B:EARLY,END" ;;
esac
for k in $(seq 1 "${ROUNDS:-14}"); do for a in $arms; do play "$k" "$a"; done; done
