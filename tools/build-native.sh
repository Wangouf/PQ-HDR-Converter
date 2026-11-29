#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:?Pass host, arm64-v8a or x86_64}"
build="$(mkdir -p "${2:-$root/build/$mode}" && cd "${2:-$root/build/$mode}" && pwd)"
prefix="$build/prefix"
toolchain=()
if [[ "$mode" != host ]]; then
  ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to an Android NDK r28c directory}"
  toolchain=("-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake"
    "-DANDROID_ABI=$mode" -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_shared
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON)
fi
common=(-G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_POLICY_VERSION_MINIMUM=3.5
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON "-DCMAKE_INSTALL_PREFIX=$prefix"
  -DCMAKE_INSTALL_LIBDIR=lib)
configure() {
  local component="$1"
  shift
  cmake -S "$root/third_party/$component" -B "$build/$component" "${common[@]}" "${toolchain[@]}" "$@"
}
compile() {
  cmake --build "$build/$1" --parallel "${BUILD_JOBS:-5}"
  cmake --install "$build/$1"
}
configure jpeg -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_SIMD=OFF -DWITH_TURBOJPEG=OFF
compile jpeg
configure de265 -DBUILD_SHARED_LIBS=ON -DENABLE_SDL=OFF -DENABLE_DECODER=OFF
compile de265
configure heif -DBUILD_SHARED_LIBS=ON -DWITH_EXAMPLES=OFF -DWITH_GDK_PIXBUF=OFF -DBUILD_TESTING=OFF   -DBUILD_DOCUMENTATION=OFF -DWITH_LIBSHARPYUV=OFF -DENABLE_PLUGIN_LOADING=OFF   -DWITH_X265=OFF -DWITH_X264=OFF -DWITH_OpenH264_DECODER=OFF -DWITH_AOM_DECODER=OFF   -DWITH_AOM_ENCODER=OFF -DWITH_KVAZAAR=OFF -DENABLE_PARALLEL_TILE_DECODING=ON   "-DLIBDE265_INCLUDE_DIR=$prefix/include" "-DLIBDE265_LIBRARY=$prefix/lib/libde265.so"
compile heif
configure uhdr -DBUILD_SHARED_LIBS=OFF -DUHDR_BUILD_EXAMPLES=OFF -DUHDR_ENABLE_INSTALL=ON   -DUHDR_WRITE_XMP=ON -DUHDR_WRITE_ISO=ON -DUHDR_ENABLE_GLES=OFF -DUHDR_ENABLE_INTRINSICS=OFF   "-DJPEG_INCLUDE_DIR=$prefix/include" "-DJPEG_LIBRARY=$prefix/lib/libjpeg.a"
compile uhdr
# Upstream skips install rules on Android. Stage the API and static library explicitly.
cmake -E copy_if_different "$build/uhdr/libuhdr.a" "$prefix/lib/libuhdr.a"
cmake -E copy_if_different "$root/third_party/uhdr/ultrahdr_api.h" "$prefix/include/ultrahdr_api.h"
cmake -S "$root/app/src/main/cpp" -B "$build/app" "${common[@]}" "${toolchain[@]}"   "-DCODEC_PREFIX=$prefix"
cmake --build "$build/app" --parallel "${BUILD_JOBS:-5}"
