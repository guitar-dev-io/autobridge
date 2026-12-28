#!/usr/bin/env bash
# AutoBridge: build, install and open the side-by-side debug copy ("AutoBridge Debug",
# package dev.autobridge.debug) on the connected phone. It sits next to the real,
# release-signed app, so the signature clash never happens and the real app's data is kept.
#
# Usage:
#   scripts/debug-run.sh                 build + install + open (personal flavor)
#   scripts/debug-run.sh safe|lab        same, another flavor
#   scripts/debug-run.sh --no-build      just open the copy already installed
#   scripts/debug-run.sh --log           build + install + open, then follow the app's log
#   (flags and flavor can be combined: scripts/debug-run.sh lab --log)
set -euo pipefail

PKG="dev.autobridge.debug"
ACTIVITY="dev.autobridge.MainActivity"
flavor="personal"
build=1
log=0

for arg in "$@"; do
  case "$arg" in
    personal|safe|lab) flavor="$arg" ;;
    --no-build) build=0 ;;
    --log) log=1 ;;
    -h|--help) sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown argument: $arg (try --help)" >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")/.."

if ! adb get-state >/dev/null 2>&1; then
  echo "No phone found. Connect it (USB or wireless debugging) and check 'adb devices'." >&2
  exit 1
fi

if [ "$build" = 1 ]; then
  task="install$(tr '[:lower:]' '[:upper:]' <<<"${flavor:0:1}")${flavor:1}Debug"
  echo "==> ./gradlew :app:$task -PdebugSuffix=1"
  ./gradlew ":app:$task" -PdebugSuffix=1
fi

echo "==> Opening $PKG"
adb shell am start -n "$PKG/$ACTIVITY" >/dev/null

if [ "$log" = 1 ]; then
  sleep 1
  pid="$(adb shell pidof "$PKG" | tr -d '\r')"
  if [ -z "$pid" ]; then
    echo "The app is not running (crashed on start?). Showing recent errors:" >&2
    adb logcat -d -b crash | tail -40
    exit 1
  fi
  echo "==> Following log of pid $pid (Ctrl-C to stop)"
  adb logcat --pid="$pid"
fi
