#!/usr/bin/env bash
# DTMB IQ loopback, no SDR connected. Uses the archive tree grant on the AVD.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ ${1:-} == emulator-* ]]
target=(adb -s "$1")
./gradlew --offline --console=plain :app:assembleDebug :app:assembleDebugAndroidTest
"${target[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${target[@]}" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
dir=$(mktemp -d)
fixture="dtmb-$(uuidgen)"
remote="/sdcard/Documents/PlutoDroid/$fixture"
trap 'rm -rf "$dir"; "${target[@]}" shell rm -f "$remote.iq" "$remote.ofdm" "$remote.ts"' EXIT
ffmpeg -loglevel error -f lavfi -i 'testsrc2=size=480x270:rate=25' \
    -f lavfi -i 'smptebars=size=480x270:rate=25' -f lavfi -i 'sine=frequency=500' \
    -map 0:v -map 2:a -map 1:v -map 2:a -t 20 -c:v libx264 -preset ultrafast \
    -b:v 500k -g 25 -c:a mp2 -b:a 128k \
    -program 'program_num=41:title=Test Motion:st=0:st=1' \
    -program 'program_num=42:title=Test Bars:st=2:st=3' -f mpegts "$dir/test.ts"
"${PYTHON:-python3}" tools/tv-fixtures.py "$dir"
for ext in iq ofdm ts; do
    "${target[@]}" push "$dir/test.$ext" "$remote.$ext"
done
"${target[@]}" shell am instrument -w -e fixture "$fixture" org.plutodroid.test/org.plutodroid.ArchiveCheck | tee "$dir/result"
grep -q 'PASS DTMB' "$dir/result"
