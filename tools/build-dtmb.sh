#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../app"
mkdir -p build/dtmb build/tv-libs/arm64-v8a build/tv-data
cd build/dtmb
rev=2cc94c012128d6fa3e8d6de456b3bb57e51990a9
verify(){ echo "87ecbf94ae4873bcc65c3a284ab4e2bfeecf26f2f8135a2f0ff2d98af8338c41  src.tgz" | shasum -a256 -c -; }
if ! verify >/dev/null 2>&1; then
    curl -fsSL --retry 3 "https://codeload.github.com/ningzichun/dtmb-sdr/tar.gz/$rev" -o src.tgz
    verify
fi
tar xzf src.tgz --strip-components=1
cp LICENSE ../tv-data/dtmb-LICENSE.txt
cp python/dtmb/data/*.alist ../tv-data/
ndk="$ANDROID_HOME/ndk/28.2.13676358"
cm="$ANDROID_HOME/cmake/3.22.1/bin"
verify_fft(){ echo "56c932549852cddcfafdab3820b0200c7742675be92179e59e6215b340e26467  fftw.tgz" | shasum -a256 -c -; }
if ! verify_fft >/dev/null 2>&1; then
    curl -fsSL --retry 3 https://www.fftw.org/fftw-3.3.10.tar.gz -o fftw.tgz
    verify_fft
fi
tar xzf fftw.tgz
cp fftw-3.3.10/COPYING ../tv-data/fftw-COPYING.txt
"$cm/cmake" -S fftw-3.3.10 -B fft-android -G Ninja -DCMAKE_MAKE_PROGRAM="$cm/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release -DENABLE_FLOAT=ON \
    -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON
"$cm/cmake" --build fft-android -j 8 --target fftw3f
"$cm/cmake" -S core/cpp -B android -G Ninja -DCMAKE_MAKE_PROGRAM="$cm/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
    -DDTMB_CORE_BUILD_TESTS=OFF -DDTMB_CORE_ENABLE_FFTW=ON \
    -DFFTW3F_INCLUDE_DIR="$PWD/fftw-3.3.10/api" -DFFTW3F_LIBRARY="$PWD/fft-android/libfftw3f.a" \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
stages=(ci8_resample c3780_extract deinterleave_qam64 ldpc_bch_decode)
"$cm/cmake" --build android -j 6 --target "${stages[@]/#/dtmb_core_}"
for name in "${stages[@]}"; do
    cp "android/dtmb_core_$name" "../tv-libs/arm64-v8a/libdtmb_$name.so"
done
compiler=("$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++)
"${compiler[0]}" -O3 -std=c++17 -static-libstdc++ -Wl,-z,max-page-size=16384 \
    ../../../tools/dtmb-pipe.cpp -o ../tv-libs/arm64-v8a/libdtmb_pipe.so
