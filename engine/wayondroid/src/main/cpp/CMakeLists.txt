cmake_minimum_required(VERSION 3.22.1)

project("opendroid_wayondroid_adapter" VERSION 0.1.0 LANGUAGES C CXX)

if(NOT DEFINED WAYONDROID_STAGED_DIR OR NOT EXISTS "${WAYONDROID_STAGED_DIR}/app/src/main/cpp/CMakeLists.txt")
    message(FATAL_ERROR
        "WAYONDROID_STAGED_DIR is not staged: '${WAYONDROID_STAGED_DIR}'. "
        "Run :engine:wayondroid:stageWayondroidSources first.")
endif()

string(REGEX REPLACE "(^| )-O[01s]?($| )" "\\1-O2\\2" CMAKE_C_FLAGS_DEBUG "${CMAKE_C_FLAGS_DEBUG}")
string(REGEX REPLACE "(^| )-O[01s]?($| )" "\\1-O2\\2" CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG}")

add_subdirectory(
    "${WAYONDROID_STAGED_DIR}/app/src/main/cpp"
    "${CMAKE_CURRENT_BINARY_DIR}/wayondroid-cpp"
)

# OpenDroid adapter-only JNI helper for pre-boot rootfs extraction so guest HAL/su
# overlays can be staged cleanly on the very first boot without modifying third_party/wayondroid.
add_library(opendroid_rootfs SHARED opendroid_rootfs_jni.cpp)
target_compile_options(opendroid_rootfs PRIVATE -O2)
target_link_libraries(opendroid_rootfs PRIVATE vine_core)
target_link_options(opendroid_rootfs PRIVATE -Wl,-z,max-page-size=16384)
