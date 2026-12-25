cmake_minimum_required(VERSION 3.22.1)
project(arcshell_xemu_frontend LANGUAGES C CXX)

add_library(arcshell_xemu SHARED xemu_frontend.cpp frame_gen/framegen.cpp)
target_compile_features(arcshell_xemu PRIVATE cxx_std_17)
target_include_directories(arcshell_xemu PRIVATE frame_gen)
target_compile_options(arcshell_xemu PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(arcshell_xemu PRIVATE android log vulkan aaudio dl)
