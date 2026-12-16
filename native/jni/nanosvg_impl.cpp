// libslic3r's SVG import (Format/svg.cpp) calls nanosvg, whose implementation
// desktop Orca compiles inside its GUI library. We don't build the GUI, so the
// single-header implementation lives here.
#define NANOSVG_IMPLEMENTATION
#include "nanosvg/nanosvg.h"
