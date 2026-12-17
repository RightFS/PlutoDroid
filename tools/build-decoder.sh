#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../app"
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"
mkdir -p build/decoder/libs/arm64-v8a
cd build/decoder
rev=046baf1ec4e813fe77761664c2b4b51eb9d774c8
git init -q rtl
git -C rtl cat-file -e "$rev" 2>/dev/null || git -C rtl fetch --depth 1 https://github.com/merbanan/rtl_433.git "$rev"
git -C rtl checkout -q -f "$rev"
git -C rtl apply ../../../../tools/disable-rtltcp-output.patch
git -C rtl apply ../../../../tools/generic-remote-timing.patch
cmake -G Ninja -S rtl -B native -DCMAKE_TOOLCHAIN_FILE="$ANDROID_HOME/ndk/28.2.13676358/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release -DENABLE_RTLSDR=OFF -DENABLE_SOAPYSDR=OFF
cmake --build native --target rtl_433 -j8
cp native/src/rtl_433 libs/arm64-v8a/librtl433.so
