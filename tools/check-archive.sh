#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
serial=${1:?Specify arm64 emulator serial}
[[ $serial == emulator-* ]]
target=(adb -s "$serial")
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
if [[ -n ${2:-} ]]; then
    cp "$2" "$dir/input"
else
    curl -fsSL https://raw.githubusercontent.com/merbanan/rtl_433_tests/38fe4dabbe6e7646941f0e0802bf886796e3fc74/tests/generic_remote/01/gfile001.cu8 -o "$dir/input"
fi
echo "2e9e30926932fa9343285917a1de99f4e27e6ffe4c818e898b3c60e464b80a60  $dir/input" | shasum -a256 -c -
./gradlew --console=plain :app:assembleDebug :app:assembleDebugAndroidTest
lib=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.1.20" -name '*.jar' | head -1)
java -cp "app/build/tmp/kotlin-classes/debug:$lib" tools/OffsetReplay.java "$dir/input" 500000 123000 "$dir" "$dir/test.raw"
"${target[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${target[@]}" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
fixture="archive-$(uuidgen).raw"
remote="/sdcard/Documents/PlutoDroid/$fixture"
trap 'rm -rf "$dir"; "${target[@]}" shell rm -f "$remote"' EXIT
"${target[@]}" push "$dir/test.raw" "$remote"
"${target[@]}" shell am instrument -w -e fixture "$fixture" org.plutodroid.test/org.plutodroid.ArchiveCheck | tee "$dir/result"
grep -q 'PASS archive' "$dir/result"
