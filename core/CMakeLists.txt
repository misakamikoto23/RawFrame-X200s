cmake_minimum_required(VERSION 3.16)
project(rawframe_core VERSION 1.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(rawframe_core STATIC
    src/rawframe_core.cpp
)

target_include_directories(rawframe_core
    PUBLIC
        $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}/include>
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

if(CMAKE_CXX_COMPILER_ID MATCHES "Clang|GNU")
    target_compile_options(rawframe_core PRIVATE -O3 -fno-strict-aliasing -Wall -Wextra)
endif()

include(CTest)
if(BUILD_TESTING)
    add_executable(core_abi_test tests/CoreAbiTest.cpp)
    target_link_libraries(core_abi_test PRIVATE rawframe_core)
    add_test(NAME CoreAbiTest COMMAND core_abi_test)
endif()
