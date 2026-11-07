cmake_minimum_required(VERSION 3.31.6)
project(jack_native LANGUAGES C CXX)

# Keep debug symbols/assertions, but optimize CPU tensor kernels: -O0 is unusably
# slow for on-device decoding. This does not change Gradle/SDK or the source pin.
add_compile_options("$<$<CONFIG:Debug>:-O2>")

if(NOT ANDROID OR NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "JACK native smoke test supports Android arm64-v8a only")
endif()

# Upstream v0.8.0. Keep this source checkout pinned; see third_party/README.md.
set(LLAMA_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/llama.cpp")
find_package(Git REQUIRED)
execute_process(COMMAND "${GIT_EXECUTABLE}" -c "safe.directory=${LLAMA_SOURCE}"
    rev-parse HEAD WORKING_DIRECTORY "${LLAMA_SOURCE}"
    OUTPUT_VARIABLE LLAMA_COMMIT OUTPUT_STRIP_TRAILING_WHITESPACE
    COMMAND_ERROR_IS_FATAL ANY)
if(NOT LLAMA_COMMIT STREQUAL "8642541b255bfb5dc39cd351a178be09013a55d6")
    message(FATAL_ERROR "Unexpected llama.cpp commit: ${LLAMA_COMMIT}")
endif()

# NDK toolchain/ABI/API level are supplied by Android Gradle externalNativeBuild.
# Portable CPU-only build, no tools, server, model downloads or optional runtimes.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_IS_DEV OFF CACHE BOOL "" FORCE)
foreach(feature LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS
        LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER LLAMA_BUILD_APP LLAMA_OPENSSL
        GGML_NATIVE GGML_OPENMP GGML_LLAMAFILE GGML_CPU_KLEIDIAI GGML_BACKEND_DL)
    set(${feature} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory("${LLAMA_SOURCE}" "${CMAKE_CURRENT_BINARY_DIR}/llama" EXCLUDE_FROM_ALL)

add_library(jack_native SHARED native_smoke.cpp gguf_validator.cpp llama_engine.cpp)
target_compile_features(jack_native PRIVATE cxx_std_17)
target_link_libraries(jack_native PRIVATE llama)


