#!/usr/bin/env bash
# Run after :app:assembleDebug, on an ARM64 test emulator.
set -euo pipefail
cd "$(dirname "$0")/.."
target=(adb -s "${1:?Pass emulator serial}")
[[ $1 == emulator-* ]]
dir=$(mktemp -d)
remote=$("${target[@]}" shell mktemp -d /data/local/tmp/pd-offset.XXXXXX)
[[ $remote =~ ^/data/local/tmp/pd-offset\.[a-zA-Z0-9]+$ ]]
cleanup() {
    "${target[@]}" shell "rm -f $remote/librtl433.so $remote/*.cs16; rmdir $remote" || true
    rm -rf "$dir"
}
trap cleanup EXIT
curl -fsSL https://raw.githubusercontent.com/merbanan/rtl_433_tests/38fe4dabbe6e7646941f0e0802bf886796e3fc74/tests/generic_remote/01/gfile001.cu8 -o "$dir/input"
echo "2e9e30926932fa9343285917a1de99f4e27e6ffe4c818e898b3c60e464b80a60  $dir/input" | shasum -a256 -c -
"${target[@]}" push app/build/decoder/libs/arm64-v8a/librtl433.so "$remote" >/dev/null
"${target[@]}" shell chmod 700 "$remote/librtl433.so"
lib=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.1.20" -name '*.jar' | head -1)
javac -cp "app/build/tmp/kotlin-classes/debug:$lib" -d "$dir" tools/OffsetReplay.java
for sample in '500000 250000 0' '500000 250000 75000' '500000 500000 123000' '500000 500000 -123000' '2500000 500000 123000' '1000000 1000000 -350000' '2000000 2000000 750000' '2000000 2000000 -750000'; do
    read -r rate output offset <<<"$sample"
    java -cp "$dir:app/build/tmp/kotlin-classes/debug:$lib" OffsetReplay "$dir/input" "$rate" "$offset" "$dir"
    "${target[@]}" push "$dir/$output.cs16" "$remote" >/dev/null 2>&1
    result=$("${target[@]}" shell "cd $remote && ./librtl433.so -r cs16:- -s $output -f 433920000 -F json -C si < $output.cs16 2>/dev/null")
    echo "$result" | grep -q 'Generic-Remote.*"id" : 5069.*"cmd" : 192' || { echo "FAIL $sample"; exit 1; }
    echo "PASS $rate -> $output S/s, offset $offset Hz"
done
