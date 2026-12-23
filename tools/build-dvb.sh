#!/usr/bin/env bash
# LeanSDR (GPL-3.0-or-later), separate executable for DVB-S and DVB-S2.
set -euo pipefail
cd "$(dirname "$0")/../app"
mkdir -p build/dvb/work build/dvb-libs/arm64-v8a
cd build/dvb/work
rev=84c59e1c7a1a79338d5722d63f28640cc9d350f3
hash=47377b0b2b28c949477245af3a3f087009ac64a9e110602bbcf8f1a10a6a86db
verify() { echo "$hash  source.tar.gz" | shasum -a256 -c -; }
if ! verify >/dev/null 2>&1; then
    curl -fLsS --retry 3 "https://codeload.github.com/pabr/leansdr/tar.gz/$rev" -o source.tar.gz
    verify
fi
tar xzf source.tar.gz --strip-components=1
# Bionic lacks exp10f. Clang requires explicit zeroing of variable length arrays.
sed -i.bak 's/exp10f(-mer\/20)/powf(10.0f,-mer\/20)/' src/leansdr/sdr.h
sed -i.bak 's/TGF C\[NN\]={1,}, B\[NN\]={1,};/TGF C[NN], B[NN]; memset(C,0,sizeof(C)); memset(B,0,sizeof(B)); C[0]=B[0]=1;/' src/leansdr/bch.h
compiler=("$ANDROID_HOME"/ndk/28.2.13676358/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++)
"${compiler[0]}" -DLEANSDR_EXTENSIONS -std=c++17 -O3 -fPIE -pie -static-libstdc++ -Wl,-z,max-page-size=16384 -Isrc src/apps/leandvb.cc -o ../../dvb-libs/arm64-v8a/libleandvb.so
