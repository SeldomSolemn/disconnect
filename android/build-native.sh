#!/usr/bin/env bash
# Builds llama.cpp and the bridge to it for the phone: build/native/lib/arm64-v8a/*.so, which build.sh puts
# in the APK. CMake and the NDK only, no Gradle. The llama.cpp sources are read from a folder that is already
# on this machine, and that folder is not written to.
#
# One thing is downloaded, the first time: the sources of Arm's KleidiAI kernels, a release archive from
# github.com/ARM-software/kleidiai that llama.cpp's own build fetches and checks against a hash. It is kept
# in build/native/deps, which --clean leaves alone. KLEIDIAI=0 builds without the kernels and downloads nothing.
#
#   ./build-native.sh              build for arm64-v8a
#   ./build-native.sh --host-test  build native/host_test for this machine instead (see native/host_test.cpp)
#   ./build-native.sh --clean      forget the build folders first
#
#   LLAMA_CPP_DIR   the llama.cpp source tree (default ~/src/llama.cpp)
#   ANDROID_NDK     the NDK (default: the newest under $ANDROID_SDK_ROOT/ndk)
#   KLEIDIAI        0 to leave Arm's KleidiAI kernels out (default 1)
set -euo pipefail
cd "$(dirname "$0")"
. ./env.sh

ABI=arm64-v8a
MIN_SDK=26
LLAMA_CPP_DIR="${LLAMA_CPP_DIR:-$HOME/src/llama.cpp}"
WORK=build/native
HOST=0
for arg in "$@"; do
  case "$arg" in
    --host-test) HOST=1 ;;
    --clean) rm -rf "$WORK/cmake-$ABI" "$WORK/cmake-host" "$WORK/lib" ;;
    *) echo "unknown option $arg" >&2; exit 2 ;;
  esac
done

[ -f "$LLAMA_CPP_DIR/include/llama.h" ] || {
  echo "No llama.cpp sources at $LLAMA_CPP_DIR. Set LLAMA_CPP_DIR to a checkout of https://github.com/ggml-org/llama.cpp" >&2
  exit 1
}
command -v cmake >/dev/null || { echo "cmake is needed" >&2; exit 1; }
GENERATOR=()
command -v ninja >/dev/null && GENERATOR=(-G Ninja)

if [ "$HOST" = 1 ]; then
  cmake -S native -B "$WORK/cmake-host" "${GENERATOR[@]}" -DCMAKE_BUILD_TYPE=Release -DLLAMA_CPP_DIR="$LLAMA_CPP_DIR"
  cmake --build "$WORK/cmake-host" --target host_test -j "$(nproc)"
  echo "$PWD/$WORK/cmake-host/bin/host_test"
  exit 0
fi

NDK="${ANDROID_NDK:-}"
if [ -z "$NDK" ]; then
  NDK="$(ls -d "$ANDROID_SDK_ROOT"/ndk/*/ 2>/dev/null | sort -V | tail -n 1 || true)"
  NDK="${NDK%/}"
fi
[ -f "$NDK/build/cmake/android.toolchain.cmake" ] || {
  echo "No Android NDK under $ANDROID_SDK_ROOT/ndk. Install one:" >&2
  echo "  $ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager 'ndk;27.3.13750724'" >&2
  exit 1
}
STRIP="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip | head -n 1)"
READELF="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-readelf | head -n 1)"

cmake -S native -B "$WORK/cmake-$ABI" "${GENERATOR[@]}" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM="android-$MIN_SDK" \
  -DANDROID_STL=c++_static \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DCMAKE_BUILD_TYPE=Release \
  -DDISCONNECT_KLEIDIAI="$([ "${KLEIDIAI:-1}" = 0 ] && echo OFF || echo ON)" \
  -DFETCHCONTENT_BASE_DIR="$PWD/$WORK/deps" \
  -DLLAMA_CPP_DIR="$LLAMA_CPP_DIR"
# every library found there afterwards goes in the APK: one that this llama.cpp no longer builds must not be
# left over from an earlier build (what is still wanted is linked again from its objects, which is quick)
rm -f "$WORK/cmake-$ABI"/bin/*.so
cmake --build "$WORK/cmake-$ABI" -j "$(nproc)"

# What goes in the APK: stripped copies, and nothing left over from an earlier build
LIB="$WORK/lib/$ABI"
rm -rf "$LIB"
mkdir -p "$LIB"
for so in "$WORK/cmake-$ABI"/bin/*.so; do
  "$STRIP" --strip-unneeded -o "$LIB/$(basename "$so")" "$so"
done
[ -f "$LIB/libdisconnect_llama.so" ] || { echo "libdisconnect_llama.so was not built" >&2; exit 1; }
ls "$LIB"/libggml-cpu-*.so >/dev/null 2>&1 || { echo "no libggml-cpu-*.so variant was built" >&2; exit 1; }
# ggml's threads are its own (GGML_OPENMP is off, see native/CMakeLists.txt): nothing may ask for the OpenMP
# library, which is not part of Android and is no longer put in the APK
if [ -n "$("$READELF" -dW "$LIB"/*.so | grep 'NEEDED.*\[libomp\.so\]' || true)" ]; then
  echo "a library still needs libomp.so, though OpenMP is switched off" >&2
  exit 1
fi

# Each one has to be an ARM64 library that loads on a phone with 16 KB pages and needs nothing the phone
# or the APK does not have
for so in "$LIB"/*.so; do
  "$READELF" -h "$so" | grep -q 'Machine:.*AArch64' || { echo "$so is not ARM64" >&2; exit 1; }
  while read -r align; do
    [ $((align)) -ge 16384 ] || { echo "$so has a LOAD segment aligned to $align, below 16 KB" >&2; exit 1; }
  done < <("$READELF" -lW "$so" | awk '$1 == "LOAD" { print $NF }')
  while read -r needed; do
    case "$needed" in
      libc.so|libm.so|libdl.so|liblog.so|libandroid.so) ;;
      *) [ -f "$LIB/$needed" ] || { echo "$so needs $needed, which is not in the APK" >&2; exit 1; } ;;
    esac
  done < <("$READELF" -dW "$so" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
done

git -C "$LLAMA_CPP_DIR" rev-parse HEAD > "$WORK/lib/llama.cpp.commit" 2>/dev/null || echo unknown > "$WORK/lib/llama.cpp.commit"
ls -l "$LIB"
echo "llama.cpp $(cat "$WORK/lib/llama.cpp.commit"), NDK $(basename "$NDK")"
