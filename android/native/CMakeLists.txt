# libdisconnect_llama.so: llama.cpp for the phone, behind the few calls of engine.h, and with it what voice mode
# hears and speaks with, behind the calls of voice.h: whisper.cpp, and llama.cpp's own libmtmd, which runs Phonon.
# Built by ../build-native.sh, which passes LLAMA_CPP_DIR, WHISPER_CPP_DIR and the NDK's toolchain file. No Gradle.
cmake_minimum_required(VERSION 3.22)
project(disconnect_llama C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if (NOT LLAMA_CPP_DIR OR NOT EXISTS "${LLAMA_CPP_DIR}/include/llama.h")
    message(FATAL_ERROR "LLAMA_CPP_DIR must point at a llama.cpp source tree (got '${LLAMA_CPP_DIR}')")
endif()
if (NOT WHISPER_CPP_DIR OR NOT EXISTS "${WHISPER_CPP_DIR}/include/whisper.h")
    message(FATAL_ERROR "WHISPER_CPP_DIR must point at a whisper.cpp source tree (got '${WHISPER_CPP_DIR}')")
endif()

# What llama.cpp is asked to build: its library and the "common" one beside it (chat templates, sampling). Nothing
# that goes on a network, no tools, no server; the processor only.
set(LLAMA_BUILD_COMMON   ON  CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
# libmtmd alone, without llama.cpp's tools: voice mode speaks with it (Phonon is one of its models)
set(LLAMA_BUILD_MTMD     ON  CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS     OFF CACHE BOOL "" FORCE)
set(LLAMA_LLGUIDANCE     OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE       OFF CACHE BOOL "" FORCE)
# ggml's own pool of threads instead of OpenMP's. On a phone the engine keeps that pool on the fast cores
# (cores.h); LLVM's OpenMP runtime lets its threads onto the small ones, where one slow thread holds up all the
# others at the end of every step. It also was one more library to ship.
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)

if (ANDROID)
    # One libggml-cpu-android_*.so per generation of ARM processor (plain ARMv8.0, dotprod, fp16, i8mm, SVE2,
    # SME). ggml loads the best one the phone's processor can run, so a Tensor G4 gets dotprod and i8mm and an
    # old ARMv8.0 phone does not crash on an instruction it lacks.
    set(BUILD_SHARED_LIBS     ON  CACHE BOOL "" FORCE)
    set(GGML_NATIVE           OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
    # Arm's KleidiAI kernels for multiplying with quantized weights, built into every variant; which of them
    # a phone can use is found out when the library is loaded. llama.cpp fetches their sources (a release
    # archive from github.com/ARM-software/kleidiai, checked against a hash) while it is configured:
    # build-native.sh keeps the download between builds, and DISCONNECT_KLEIDIAI=OFF builds without them.
    option(DISCONNECT_KLEIDIAI "Build Arm's KleidiAI kernels into the processor variants" ON)
    set(GGML_CPU_KLEIDIAI ${DISCONNECT_KLEIDIAI} CACHE BOOL "" FORCE)

    # Android 15 and later may run with 16 KB memory pages: every library here is laid out for them.
    add_link_options("LINKER:-z,max-page-size=16384")
    add_compile_definitions(__BIONIC_NO_PAGE_SIZE_MACRO)
else()
    # a desk machine: one static build for this processor, for host_test
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
endif()

add_subdirectory("${LLAMA_CPP_DIR}" llama.cpp EXCLUDE_FROM_ALL)

# llama.cpp puts its libraries in bin/ of the build folder; ours goes beside them, for build-native.sh to collect
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")

# whisper.cpp: its one source file, compiled against the ggml that llama.cpp brings. Its own copy of ggml is not
# built, and there is one set of processor kernels in the app for all three: chat model, hearing, speaking.
add_library(disconnect_whisper STATIC "${WHISPER_CPP_DIR}/src/whisper.cpp")
# (a hook for an encoder on Apple's processors, which whisper.cpp calls by name: empty everywhere else)
if (EXISTS "${WHISPER_CPP_DIR}/src/aneforge/whisper-aneforge.cpp")
    target_sources(disconnect_whisper PRIVATE "${WHISPER_CPP_DIR}/src/aneforge/whisper-aneforge.cpp")
endif()
target_include_directories(disconnect_whisper PUBLIC "${WHISPER_CPP_DIR}/include" PRIVATE "${WHISPER_CPP_DIR}/src")
target_compile_definitions(disconnect_whisper PRIVATE WHISPER_VERSION="disconnect")
target_compile_options(disconnect_whisper PRIVATE -fvisibility=hidden -w)
target_link_libraries(disconnect_whisper PUBLIC ggml)

if (ANDROID)
    add_library(disconnect_llama SHARED engine.cpp llama_jni.cpp voice.cpp voice_jni.cpp)
    target_link_libraries(disconnect_llama PRIVATE disconnect_whisper mtmd llama-common llama ggml android log ${CMAKE_DL_LIBS})
    target_compile_options(disconnect_llama PRIVATE -Wall -Wextra -fvisibility=hidden)

    # EXCLUDE_FROM_ALL above keeps llama.cpp's other targets out; the variants are loaded by name at run time,
    # so nothing links to them and they have to be asked for
    if (NOT GGML_AVAILABLE_BACKENDS)
        message(FATAL_ERROR "llama.cpp did not define any processor backend")
    endif()
    add_custom_target(disconnect_backends ALL DEPENDS ${GGML_AVAILABLE_BACKENDS})
else()
    add_executable(host_test engine.cpp voice.cpp host_test.cpp)
    target_link_libraries(host_test PRIVATE disconnect_whisper mtmd llama-common llama ggml ${CMAKE_DL_LIBS})
    target_compile_options(host_test PRIVATE -Wall -Wextra)
endif()
