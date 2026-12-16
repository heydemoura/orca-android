# Built as a subdirectory of OrcaSlicer's top-level CMake (ORCA_JNI_DIR), so every libslic3r target is in scope.
add_library(orcacore SHARED orcacore.cpp nanosvg_impl.cpp)
target_include_directories(orcacore PRIVATE ${CMAKE_SOURCE_DIR}/src ${CMAKE_BINARY_DIR}/src ${CMAKE_SOURCE_DIR}/deps_src)
target_link_libraries(orcacore PRIVATE libslic3r boost_libs log android)
target_link_options(orcacore PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
set_target_properties(orcacore PROPERTIES CXX_VISIBILITY_PRESET hidden)
