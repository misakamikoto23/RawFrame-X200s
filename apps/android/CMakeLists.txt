cmake_minimum_required(VERSION 3.22.1)
project(rawframe_android LANGUAGES CXX)

# The portable library must not depend on the arm64-only X200s codec.
function(rawframe_jni target source)
    add_library(${target} SHARED native/${source})
    target_compile_features(${target} PRIVATE cxx_std_17)
    target_include_directories(${target} PRIVATE ../../core/src)
    target_compile_options(${target} PRIVATE -O3 -fno-strict-aliasing -fvisibility=hidden)
    # Keep the previous 16 KiB ELF alignment on 32-bit ABIs as well as 64-bit.
    target_link_options(${target} PRIVATE "-Wl,-z,max-page-size=16384")
endfunction()

rawframe_jni(rawshift portable_shift.cpp)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    rawframe_jni(rawcodec encoder.cpp)
endif()
