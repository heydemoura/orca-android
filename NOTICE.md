# Notices

Orca Mobile is an Android port of [OrcaSlicer](https://github.com/OrcaSlicer/OrcaSlicer) 2.5.4.

Copyright (C) 2026 the Orca Mobile contributors.
Copyright (C) SoftFever and the OrcaSlicer contributors.
OrcaSlicer is based on Bambu Studio by Bambu Lab, which is based on PrusaSlicer by Prusa Research,
which is based on Slic3r by Alessandro Ranellucci and the RepRap community.

This program is free software: you can redistribute it and/or modify it under the terms of the
GNU Affero General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version. See [LICENSE](LICENSE).

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.

## Changes made to OrcaSlicer

The OrcaSlicer source itself is used as released (tag `v2.5.4`), with these changes, all applied by
[`native/patch_orca.py`](native/patch_orca.py):

* CMake changes so the tree configures and builds for Android (OpenGL, GLFW, curl, Python and
  everything beyond `libslic3r` are left out).
* The G-code processor reserves room for its list of moves up front, to keep memory down on phones.

Everything else (the Kotlin app in `app/`, the JNI bridge in `native/jni/`, the build scripts in
`native/`) is new code, released under the same license.

## Third-party software

The app contains the following software. The full license texts are in
[`app/src/main/assets/licenses/`](app/src/main/assets/licenses) and inside the app under
More → About Orca Mobile.

| Software | Version | License | Copyright |
|---|---|---|---|
| [OrcaSlicer (libslic3r and printer, filament and process profiles)](https://github.com/OrcaSlicer/OrcaSlicer) | 2.5.4 | AGPL-3.0 | SoftFever and the OrcaSlicer contributors; based on Bambu Studio (Bambu Lab), PrusaSlicer (Prusa Research) and Slic3r (Alessandro Ranellucci and contributors) |
| [Boost](https://www.boost.org) | 1.84.0 | BSL-1.0 | The Boost authors |
| [oneTBB](https://github.com/oneapi-src/oneTBB) | 2021.5.0 | Apache-2.0 | Intel Corporation |
| [CGAL](https://www.cgal.org) | 6.2.1 | GPL-3.0-or-later / LGPL-3.0-or-later | The CGAL Project and its member institutions |
| [GMP](https://gmplib.org) | 6.3.0 | LGPL-3.0-or-later | Free Software Foundation, Inc. |
| [MPFR](https://www.mpfr.org) | 4.2.2 | LGPL-3.0-or-later | Free Software Foundation, Inc. |
| [Open CASCADE Technology](https://github.com/Open-Cascade-SAS/OCCT) | 8.0.1 | LGPL-2.1 with the Open CASCADE exception | Open CASCADE SAS |
| [Open CASCADE exception](https://github.com/Open-Cascade-SAS/OCCT) | 8.0.1 | OCCT exception 1.0 | Open CASCADE SAS |
| [OpenCV](https://opencv.org) | 4.14.0 | Apache-2.0 | The OpenCV authors |
| [Open Asset Import Library (assimp)](https://github.com/assimp/assimp) | 5.4.3 | BSD-3-Clause | The assimp team |
| [Draco](https://github.com/google/draco) | 1.5.7 | Apache-2.0 | Google LLC |
| [Eigen](https://eigen.tuxfamily.org) | 5.0.1 | MPL-2.0 | The Eigen authors |
| [libigl](https://libigl.github.io) | (bundled with OrcaSlicer) | MPL-2.0 | The libigl authors |
| [Expat](https://libexpat.github.io) | 2.10.0 | MIT | Thai Open Source Software Center Ltd, Clark Cooper and the Expat maintainers |
| [libjpeg-turbo](https://libjpeg-turbo.org) | 3.2.0 | IJG / BSD-3-Clause / Zlib | The libjpeg-turbo Project and the Independent JPEG Group |
| [libpng](http://www.libpng.org) | 1.6.59 | libpng-2.0 | The libpng authors |
| [zlib](https://zlib.net) | 1.2.13 | Zlib | Jean-loup Gailly and Mark Adler |
| [cereal](https://uscilab.github.io/cereal) | 1.3.0 | BSD-3-Clause | Randolph Voorhies, Shane Grant |
| [Qhull](http://www.qhull.org) | 8.0.2 | Qhull | C.B. Barber and The Geometry Center |
| [libnoise](https://github.com/SoftFever/Orca-deps-libnoise) | 1.0 (Orca fork) | LGPL-2.1-or-later | Jason Bevins |
| [OpenSSL](https://www.openssl.org) | 3.0.15 | Apache-2.0 | The OpenSSL Project Authors |
| [ADMesh](https://github.com/admesh/admesh) | (bundled with OrcaSlicer) | GPL-2.0-or-later | Anthony D. Martin and contributors |
| [libnest2d](https://github.com/tamasmeszaros/libnest2d) | (bundled with OrcaSlicer) | LGPL-3.0 | Tamás Mészáros |
| [MCUT](https://github.com/cutdigital/mcut) | (bundled with OrcaSlicer) | GPL-3.0 | Floyd M. Chitalu |
| [Clipper2](https://github.com/AngusJohnson/Clipper2) | (bundled with OrcaSlicer) | BSL-1.0 | Angus Johnson |
| [Anti-Grain Geometry](https://agg.sourceforge.net) | 2.4 (bundled with OrcaSlicer) | BSD-3-Clause | Maxim Shemanarev |
| [GLU tessellator](https://gitlab.freedesktop.org/mesa/glu) | (bundled with OrcaSlicer) | SGI Free Software License B 2.0 | Silicon Graphics, Inc. |
| [miniz](https://github.com/richgel999/miniz) | (bundled with OrcaSlicer) | MIT | Rich Geldreich, RAD Game Tools, Valve Software |
| [nlohmann/json](https://github.com/nlohmann/json) | (bundled with OrcaSlicer) | MIT | Niels Lohmann |
| [NanoSVG](https://github.com/memononen/nanosvg) | (bundled with OrcaSlicer) | Zlib | Mikko Mononen |
| [earcut.hpp](https://github.com/mapbox/earcut.hpp) | (bundled with OrcaSlicer) | ISC | Mapbox |
| [fast_float](https://github.com/fastfloat/fast_float) | (bundled with OrcaSlicer) | MIT | The fast_float authors |
| [ankerl::unordered_dense](https://github.com/martinus/unordered_dense) | (bundled with OrcaSlicer) | MIT | Martin Leitner-Ankerl |
| [semver.c](https://github.com/h2non/semver.c) | (bundled with OrcaSlicer) | MIT | Tomás Aparicio |
| [QOI](https://github.com/phoboslab/qoi) | (bundled with OrcaSlicer) | MIT | Dominic Szablewski |
| [stb_dxt](https://github.com/nothings/stb) | (bundled with OrcaSlicer) | BSD-2-Clause | Fabian Giesen, Yann Collet |
| [Android Jetpack (Compose, Activity, Lifecycle)](https://developer.android.com/jetpack) | see app/build.gradle.kts | Apache-2.0 | The Android Open Source Project |
| [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) | 1.10.2 | Apache-2.0 | JetBrains s.r.o. and contributors |
