# Orca Mobile

An Android port of [OrcaSlicer](https://github.com/OrcaSlicer/OrcaSlicer) (v2.5.4) built for phones. It uses
Orca's real slicing engine (`libslic3r`) and its bundled printer, filament and process profiles,
with a touch-first Jetpack Compose UI and a GLES 3 viewer.

* `app/` – Kotlin + Compose app: plate (3D view, add/move/rotate/scale STL), preset pickers and
  settings editors, G-code preview with a layer slider, and network upload/print
  (Klipper/Moonraker, OctoPrint, PrusaLink, Duet).
* `native/` – how `liborcacore.so` is built:
  * `docker/Dockerfile` – build container (Debian trixie + cmake/ninja/autotools), used with NDK r27d.
  * `toolchains/<abi>.cmake` – NDK toolchain wrappers (API 28, c++_static).
  * `scripts/deps.sh <abi> <deps…>` – Orca's own `deps/` superbuild, cross-compiled.
  * `scripts/openssl.sh <abi>` – OpenSSL 3.0 (libslic3r only uses MD5 from it).
  * `patch_orca.py <OrcaSlicer checkout>` – CMake patches so the tree configures for Android
    (skips OpenGL/GLFW/curl/Python and everything past libslic3r).
  * `scripts/build_core.sh <abi>` – builds libslic3r + `jni/orcacore.cpp` into `dist/<abi>/liborcacore.so`.
* `app/src/main/assets/resources.zip` – Orca's `resources/profiles` (JSON only), unpacked on first run.

Layout expected by the scripts (mounted at `/w` in the container): `src/OrcaSlicer`, `android-ndk-r27d`,
`tc/`, `scripts/`, `jni/`, `dl/`, `build/`, `out/`, `dist/`.

Copy `dist/<abi>/liborcacore.so` to `app/src/main/jniLibs/<abi>/` and run `./gradlew assembleDebug`.

License: AGPL-3.0, same as OrcaSlicer.
