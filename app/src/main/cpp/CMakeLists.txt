cmake_minimum_required(VERSION 3.22.1)
project(vhaec CXX)

# Predzostavená knižnica webrtc-audio-processing (AEC3) — scripts/build-aec3.sh
set(PREBUILT ${CMAKE_SOURCE_DIR}/prebuilt/${ANDROID_ABI})

add_library(vhaec SHARED vhaec.cpp)
set_target_properties(vhaec PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_include_directories(vhaec PRIVATE
    ${PREBUILT}/include
    ${PREBUILT}/include/webrtc-audio-processing-1)
target_compile_definitions(vhaec PRIVATE WEBRTC_POSIX WEBRTC_LIBRARY_IMPL)
target_compile_options(vhaec PRIVATE -fvisibility=hidden -O2)
# Statické knižnice skryjeme (--exclude-libs), aby sa nebili so symbolmi WebRTC v libjingle_peerconnection_so.
target_link_libraries(vhaec PRIVATE
    ${PREBUILT}/lib/libaec3_all.a
    log)
target_link_options(vhaec PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections -pthread)
