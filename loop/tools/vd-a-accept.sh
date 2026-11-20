#!/bin/bash
# VD-PROD-A device acceptance. Runs on emulator-5560 only; the caller owns the lease.
set -u
S=${S:-emulator-5560}
A="$HOME/Library/Android/sdk/platform-tools/adb -s $S"
OUT=/tmp/pa-prod-a/loop/specs/vd-prod
mkdir -p "$OUT"
PKG=dev.pocketagent.appui.proto
TAG() { echo "== $*"; }

# 0. Install our own build, fresh: B left its package and a pairing behind on this emulator.
TAG install
$A install -r appui/build/outputs/apk/debug/appui-debug.apk 2>&1 | tail -2
$A shell am force-stop $PKG

# Wireless debugging has to be on for adbd to listen; emulators need the TLS server property.
TAG enable-wireless-debugging
$A root >/dev/null 2>&1 || true
$A shell setprop persist.adb.tls_server.enable 1
$A shell setprop service.adb.tls.port "" 2>/dev/null || true
# `stop adbd; start adbd` kills the shell that carries the command, so adb never comes back (2026-11-19: it
# left 5560 offline with the emulator still running). `ctl.restart` hands the restart to init, which is the only
# way back over the same connection.
$A shell setprop ctl.restart adbd >/dev/null 2>&1 || true
$A wait-for-device >/dev/null 2>&1 || true
sleep 3
$A shell getprop service.adb.tls.port | tr -d '\r' | sed 's/^/service.adb.tls.port=/'

# 1. Accessibility on.
TAG accessibility
$A shell settings put secure enabled_accessibility_services "$PKG/dev.pocketagent.m0c.M0cService"
$A shell settings put secure accessibility_enabled 1
$A shell am start -n $PKG/.MainActivity >/dev/null 2>&1
sleep 3

# 2. Debug pairing (worker B's beginPairing is not in this branch): find the pairing port, read the code
#    from the system dialog, then hand both to Pairing.pair through the debug command.
record_pair() {
  $A logcat -d -s M0C:I | grep -E "pair ok=" | tail -1
}
