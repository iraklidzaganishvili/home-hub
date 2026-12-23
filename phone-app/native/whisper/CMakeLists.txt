cmake_minimum_required(VERSION 3.22)
project(ikowhisper C CXX)

# whisper.cpp (pinned + patched by build.sh) with only the CPU and Hexagon NPU backends
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2           OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE         OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL            OFF CACHE BOOL "" FORCE)
set(GGML_HEXAGON           ON  CACHE BOOL "" FORCE)
add_subdirectory(${WHISPER_SRC} whisper)

add_library(ikowhisper SHARED ikowhisper.cpp)
target_link_libraries(ikowhisper PRIVATE whisper ggml log)
