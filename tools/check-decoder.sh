#!/usr/bin/env bash
# Development-only CLI probe. Run with an arm64 Android emulator serial.
set -euo pipefail
serial=${1:?Specify emulator serial}
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
export PATH="$sdk/platform-tools:$sdk/cmake/3.22.1/bin:$PATH"
target=(adb -s "$serial")
[[ $("${target[@]}" shell getprop ro.product.cpu.abi) == arm64-v8a ]]
patch="$(cd "$(dirname "$0")" && pwd)/disable-rtltcp-output.patch"
work=$(mktemp -d)
remote=''
cleanup() {
  if [[ $remote =~ ^/data/local/tmp/pluto\.[a-zA-Z0-9]+$ ]]; then
    "${target[@]}" shell "rm -f $remote/data.cs16 $remote/rtl_433 && rmdir $remote" || true
  fi
  rm -rf "$work"
}
trap cleanup EXIT
cd "$work"
git init -q rtl
git -C rtl fetch -q --depth 1 https://github.com/merbanan/rtl_433.git 046baf1ec4e813fe77761664c2b4b51eb9d774c8
git -C rtl checkout -q FETCH_HEAD
git -C rtl apply "$patch"
git -C rtl apply "$(dirname "$patch")/generic-remote-timing.patch"
cmake -G Ninja -S rtl -B build -DCMAKE_TOOLCHAIN_FILE="$sdk/ndk/28.2.13676358/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DENABLE_RTLSDR=OFF -DENABLE_SOAPYSDR=OFF
cmake --build build --target rtl_433 -j8
curl -fsSL https://raw.githubusercontent.com/merbanan/rtl_433_tests/38fe4dabbe6e7646941f0e0802bf886796e3fc74/tests/acurite/Acurite_3-in-1/02/g001_433.92M_250k.cu8 -o data.cu8
python3 - <<'PY'
import hashlib, struct, pathlib
raw = pathlib.Path('data.cu8').read_bytes()
assert hashlib.sha256(raw).hexdigest() == 'd3d964b90b3861ddeeed7edb4e982714bcbedba29f177fa31faaeec9cea6c641'
pathlib.Path('data.cs16').write_bytes(struct.pack('<%dh' % len(raw), *((x-128)*256 for x in raw)))
PY
remote=$("${target[@]}" shell mktemp -d /data/local/tmp/pluto.XXXXXX)
[[ $remote =~ ^/data/local/tmp/pluto\.[a-zA-Z0-9]+$ ]]
"${target[@]}" push build/src/rtl_433 data.cs16 "$remote"
"${target[@]}" shell "cd $remote && chmod 700 rtl_433 && ./rtl_433 -r data.cs16 -s 250000 -F json" > events.jsonl
cat events.jsonl
python3 - <<'PY'
import json
events = [json.loads(line) for line in open('events.jsonl') if line.startswith('{')]
assert any(e.get('model')=='Acurite-3n1' and e.get('id')==7992 and e.get('humidity')==43 for e in events)
PY
