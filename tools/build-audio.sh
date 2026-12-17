#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../app"
out=build/audio/arm64-v8a
mkdir -p "$out"
compiler=("$ANDROID_HOME"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++)
"${compiler[0]}" -std=c++17 -O3 -fPIC -shared -static-libstdc++ -Wl,-z,max-page-size=16384 src/main/cpp/audio.cpp -o "$out/libplutoaudio.so"
