cmake_minimum_required(VERSION 3.22.1)
project(genesis_native CXX)

add_library(prompt3d SHARED surfacenets.cpp meshclean.cpp volume.cpp segment.cpp meshtools.cpp refine.cpp render.cpp jni_bridge.cpp)
target_compile_options(prompt3d PRIVATE -O3)
find_package(Threads REQUIRED)
target_link_libraries(prompt3d log android Threads::Threads)
