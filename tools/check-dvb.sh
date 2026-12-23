#!/usr/bin/env bash
# File-only MPEG TS loopback, no SDR connected. Uses the archive tree grant on the AVD.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ ${1:-} == emulator-* ]]
target=(adb -s "$1")
./gradlew --offline --console=plain :app:assembleDebug :app:assembleDebugAndroidTest
"${target[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${target[@]}" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
dir=$(mktemp -d)
fixture="dvb-$(uuidgen)"
remote="/sdcard/Documents/PlutoDroid/$fixture"
trap 'rm -rf "$dir"; "${target[@]}" shell rm -f "$remote-false" "$remote-true"' EXIT
src=app/build/dvb/work/src
for app in leantsgen leandvbtx; do
    c++ -O2 -std=c++17 -DF_SETPIPE_SZ=1031 -DLEANSDR_EXTENSIONS -I"$src" "$src/apps/$app.cc" -o "$dir/$app"
done
for standard in DVB-S DVB-S2; do
    s2=false
    if [[ $standard == DVB-S2 ]]; then s2=true; fi
    "$dir/leantsgen" -c 800 | "$dir/leandvbtx" --standard "$standard" --s16 -f 2 --modcod 4 --power -30 >"$dir/iq"
    "${target[@]}" push "$dir/iq" "$remote-$s2"
done
"${target[@]}" shell am instrument -w -e fixture "$fixture" org.plutodroid.test/org.plutodroid.ArchiveCheck | tee "$dir/result"
grep -q 'PASS DVB-S' "$dir/result"
