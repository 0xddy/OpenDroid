cmake_minimum_required(VERSION 3.22.1)

project("opendroid_wayondroid_adapter" VERSION 0.1.0 LANGUAGES C CXX)

if(NOT DEFINED WAYONDROID_STAGED_DIR OR NOT EXISTS "${WAYONDROID_STAGED_DIR}/app/src/main/cpp/CMakeLists.txt")
    message(FATAL_ERROR
        "WAYONDROID_STAGED_DIR is not staged: '${WAYONDROID_STAGED_DIR}'. "
        "Run :core:engine-wayondroid:stageWayondroidSources first.")
endif()

add_subdirectory(
    "${WAYONDROID_STAGED_DIR}/app/src/main/cpp"
    "${CMAKE_CURRENT_BINARY_DIR}/wayondroid-cpp"
)
