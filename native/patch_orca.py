#!/usr/bin/env python3
"""Make OrcaSlicer's top-level CMake configurable for Android (libslic3r only + our JNI lib).
Idempotent: run on a clean checkout of OrcaSlicer (tag in ORCA_TAG)."""
import sys, re, pathlib
root = pathlib.Path(sys.argv[1])
def patch(rel, old, new, count=1):
    p = root / rel; s = p.read_text()
    if new in s: return
    if old not in s: sys.exit(f"patch anchor not found in {rel}: {old[:60]!r}")
    p.write_text(s.replace(old, new, count))

top = "CMakeLists.txt"
patch(top, "find_package(CURL REQUIRED)", "if (ANDROID)\n    add_library(CURL::libcurl INTERFACE IMPORTED)\nelse ()\n    find_package(CURL REQUIRED)\nendif ()")
patch(top, "find_package(OpenGL REQUIRED)", "if (NOT ANDROID)\n    find_package(OpenGL REQUIRED)\nendif ()")
patch(top, "find_package(glfw3 REQUIRED)", "if (NOT ANDROID)\n    find_package(glfw3 REQUIRED)\nendif ()")
patch(top, "find_package(Python3 ${_bundled_python_version} EXACT REQUIRED\n    COMPONENTS Interpreter Development.Embed\n)",
      "if (NOT ANDROID)\nfind_package(Python3 ${_bundled_python_version} EXACT REQUIRED\n    COMPONENTS Interpreter Development.Embed\n)\nelse ()\n    add_library(Python3::Python INTERFACE IMPORTED)\nendif ()")
patch(top, "add_subdirectory(src)\n", "add_subdirectory(src)\nif (ORCA_JNI_DIR)\n    add_subdirectory(${ORCA_JNI_DIR} orcajni)\nendif ()\n")
patch("deps/OpenCV/OpenCV.cmake", "-DBUILD_JASPER=OFF\n", "-DBUILD_JASPER=OFF -DBUILD_ANDROID_PROJECTS=OFF -DBUILD_ANDROID_EXAMPLES=OFF -DBUILD_ANDROID_SERVICE=OFF -DBUILD_FAT_JAVA_LIB=OFF\n")
patch("src/libslic3r/CMakeLists.txt", 'set(OpenCASCADE_DIR "${CMAKE_PREFIX_PATH}/lib/cmake/occt")', 'if (NOT ANDROID)\n    set(OpenCASCADE_DIR "${CMAKE_PREFIX_PATH}/lib/cmake/occt")\nendif ()')
patch("src/CMakeLists.txt", "add_subdirectory(libslic3r)\n", "add_subdirectory(libslic3r)\nif (ANDROID)\n    return()  # Orca Mobile: only libslic3r is needed\nendif ()\n")
# GMP/MPFR are autotools builds: Orca passes the bare NDK clang as CC, which targets the *host* (glibc).
# Give them the Android target triple, a native compiler for GMP's build-time generators, and bounded -j.
gmp = "deps/GMP/GMP.cmake"
patch(gmp, '    set(_cross_compile_arg "")\n    if (CMAKE_CROSSCOMPILING)',
      '    set(_orca_android_target "")\n    set(_orca_android_env "")\n    if (ANDROID)\n        set(_orca_android_target " --target=${CMAKE_C_COMPILER_TARGET}")\n        set(_orca_android_env "CC_FOR_BUILD=cc")\n    endif ()\n\n    set(_cross_compile_arg "")\n    if (CMAKE_CROSSCOMPILING)')
patch(gmp, 'env "CC=${CMAKE_C_COMPILER}" "CXX=${CMAKE_CXX_COMPILER}"', 'env ${_orca_android_env} "CC=${CMAKE_C_COMPILER}${_orca_android_target}" "CXX=${CMAKE_CXX_COMPILER}${_orca_android_target}"')
patch(gmp, 'BUILD_COMMAND     make -j\n', 'BUILD_COMMAND     make -j${NPROC}\n')
mpfr = "deps/MPFR/MPFR.cmake"
patch(mpfr, 'env "CC=${CMAKE_C_COMPILER}" "CXX=${CMAKE_CXX_COMPILER}"', 'env "CC=${CMAKE_C_COMPILER}${_orca_android_target}" "CXX=${CMAKE_CXX_COMPILER}${_orca_android_target}"')
patch(mpfr, 'BUILD_COMMAND make -j\n', 'BUILD_COMMAND make -j${NPROC}\n')
# Memory, which a phone has less of than a desktop. The G-code processor keeps one record per move for the
# desktop's preview, in a list that doubles when it is full: for a moment a big print's moves are held twice,
# and Android ends an app that asks for more than there is. Setting the room aside first costs address space
# only (pages are used as moves arrive) and the list is never copied. Nothing else about the processor changes.
proc = "src/libslic3r/GCode/GCodeProcessor.hpp"
patch(proc, "#include <optional>\n", """#include <optional>
#ifdef __ANDROID__
#include <new>
#include <unistd.h>
#endif
""")
patch(proc, """            assert(m_result.moves.empty());
            m_result.moves.emplace_back(GCodeProcessorResult::MoveVertex());""", """            assert(m_result.moves.empty());
#ifdef __ANDROID__
            // Orca Mobile: room for a quarter of the phone's memory in moves, 3 GB of addresses at most.
            {
                const long long pages = sysconf(_SC_PHYS_PAGES), page = sysconf(_SC_PAGE_SIZE);
                const unsigned long long ram  = pages > 0 && page > 0 ? (unsigned long long)pages * (unsigned long long)page : (2ull << 30);
                const unsigned long long room = std::min<unsigned long long>(ram / 4, 3ull << 30);
                try { m_result.moves.reserve(size_t(room / sizeof(GCodeProcessorResult::MoveVertex))); } catch (const std::bad_alloc&) {}
            }
#endif
            m_result.moves.emplace_back(GCodeProcessorResult::MoveVertex());""")
print("patched")
