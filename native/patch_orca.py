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
print("patched")
