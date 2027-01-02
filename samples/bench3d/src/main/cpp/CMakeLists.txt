cmake_minimum_required(VERSION 3.22.1)

project("opendroid_bench3d" VERSION 1.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Always optimize benchmark native code even in Debug APK builds so host vs guest
# timing reflects real release-level rendering performance.
string(REGEX REPLACE "(^| )-O[01s]?($| )" "\\1-O2\\2" CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG}")

add_library(opendroid_bench3d SHARED
    bench_scene.cpp
    cpu_engine.cpp
    gles_engine.cpp
    vk_loader.cpp
    vk_engine.cpp
    bench_jni.cpp
)

target_compile_options(opendroid_bench3d PRIVATE
    -O2
    -Wall
    -Wextra
    -Wno-unused-parameter
    -Wno-missing-field-initializers
    -fno-exceptions
    -fno-rtti
)

find_library(android-lib android)
find_library(log-lib log)
find_library(egl-lib EGL)
find_library(gles3-lib GLESv3)

target_link_libraries(opendroid_bench3d PRIVATE
    ${android-lib}
    ${log-lib}
    ${egl-lib}
    ${gles3-lib}
    dl
    m
)

target_link_options(opendroid_bench3d PRIVATE
    -Wl,-z,max-page-size=16384
)
