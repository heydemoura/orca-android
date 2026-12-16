#!/bin/bash
# Run inside the orca-ndk container: /w/scripts/build_core.sh <abi>
set -e
abi=$1
D=/w/out/$abi/deps/usr/local
B=/w/build/$abi/core; mkdir -p $B; cd $B
[ -f build.ninja ] || cmake -G Ninja /w/src/OrcaSlicer \
  -DCMAKE_TOOLCHAIN_FILE=/w/tc/$abi.cmake -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_PREFIX_PATH=$D -DCMAKE_FIND_ROOT_PATH=$D \
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH -DOpenCASCADE_DIR=$D/lib/cmake/occt -DOpenCV_DIR=$D/sdk/native/jni -DSLIC3R_GUI=OFF -DSLIC3R_CAD=OFF -DSLIC3R_STATIC=ON -DSLIC3R_PCH=OFF -DSLIC3R_ENC_CHECK=OFF -DSLIC3R_WARNINGS=OFF \
  -DORCA_TOOLS=OFF -DBUILD_TESTS=OFF -DORCA_JNI_DIR=/w/jni \
  -DCMAKE_CXX_FLAGS="-fvisibility=hidden -ffunction-sections -fdata-sections" -DCMAKE_C_FLAGS="-ffunction-sections -fdata-sections" \
  > configure.log 2>&1 || { tail -40 configure.log; exit 1; }
nice -n 15 ninja -j${JOBS:-5} orcacore 2>&1 | tail -40; [ ${PIPESTATUS[0]} -eq 0 ] || exit 1
llvm-strip() { /w/android-ndk-r27d/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip "$@"; }
# strip into a temp name and rename, so nothing ever picks up a half-written library
mkdir -p /w/dist/$abi && cp orcajni/liborcacore.so /w/dist/$abi/liborcacore.so.tmp && llvm-strip --strip-unneeded /w/dist/$abi/liborcacore.so.tmp \
  && mv /w/dist/$abi/liborcacore.so.tmp /w/dist/$abi/liborcacore.so && ls -la /w/dist/$abi
