#!/bin/bash
abi=$1; shift
B=/w/build/$abi/deps; mkdir -p $B; cd $B
cmake -G Ninja /w/src/OrcaSlicer/deps -DCMAKE_TOOLCHAIN_FILE=/w/tc/$abi.cmake -DCMAKE_BUILD_TYPE=Release -DDESTDIR=/w/out/$abi/deps -DDEP_DOWNLOAD_DIR=/w/dl/deps -DSLIC3R_CAD=OFF > configure.log 2>&1 || { echo CONFIGURE_FAIL; tail -30 configure.log; exit 1; }
for t in "$@"; do echo "== $t"; if ninja dep_$t > log_$t.txt 2>&1; then echo OK $t; else echo FAIL $t; fi; done
echo ALLDONE
