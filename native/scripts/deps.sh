#!/bin/bash
# Usage: deps.sh <abi> <dep>...   (run inside the orca-ndk container, tree mounted at /w)
# DEPS_BUILD / DEPS_DEST override the build dir and install root (default /w/build/<abi>/deps, /w/out/<abi>/deps).
abi=$1; shift
B=${DEPS_BUILD:-/w/build/$abi/deps}; mkdir -p $B; cd $B
DEST=${DEPS_DEST:-/w/out/$abi/deps}
cmake -G Ninja /w/src/OrcaSlicer/deps -DCMAKE_TOOLCHAIN_FILE=/w/tc/$abi.cmake -DCMAKE_BUILD_TYPE=Release -DDESTDIR=$DEST -DDEP_DOWNLOAD_DIR=/w/dl/deps -DSLIC3R_CAD=OFF > configure.log 2>&1 || { echo CONFIGURE_FAIL; tail -30 configure.log; exit 1; }
for t in "$@"; do echo "== $t"; if ninja dep_$t > log_$t.txt 2>&1; then echo OK $t; else echo FAIL $t; fi; done
echo ALLDONE
