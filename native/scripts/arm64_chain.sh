#!/bin/bash
# Run inside the orca-ndk container: finishes the arm64 dependencies that need the GMP cross-compile fix, then the engine.
rm -rf /w/build/arm64-v8a/deps/dep_GMP-prefix /w/build/arm64-v8a/deps/dep_MPFR-prefix /w/build/arm64-v8a/deps/dep_CGAL-prefix
/w/scripts/deps.sh arm64-v8a GMP MPFR Eigen CGAL || exit 1
for f in libgmp.a libmpfr.a; do [ -f /w/out/arm64-v8a/deps/usr/local/lib/$f ] || { echo "MISSING $f"; exit 1; }; done
/w/scripts/build_core.sh arm64-v8a
