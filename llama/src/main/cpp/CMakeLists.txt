cmake_minimum_required(VERSION 3.22.1)
project(pocketrag_llama)

set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")
if(NOT EXISTS "${LLAMA_DIR}/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp source not found at ${LLAMA_DIR}. Clone it first:\n"
        "  git clone --depth 1 https://github.com/ggml-org/llama.cpp.git \"${LLAMA_DIR}\"")
endif()
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
add_subdirectory("${LLAMA_DIR}" llama_build)

add_library(pocketrag-llama SHARED llama-android.cpp)
find_library(log-lib log)
target_link_libraries(pocketrag-llama ${log-lib} llama)
