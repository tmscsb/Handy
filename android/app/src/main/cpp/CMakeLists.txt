cmake_minimum_required(VERSION 3.22)
project(handy LANGUAGES C CXX)

# transcribe.cpp, exactly as desktop Handy pins it (see app/build.gradle.kts).
if(NOT ENGINE_DIR)
    message(FATAL_ERROR "ENGINE_DIR must point at the unpacked transcribe-cpp-sys sources")
endif()

set(TRANSCRIBE_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL        OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_SHARED   ON  CACHE BOOL "" FORCE)

set(TRANSCRIBE_GGML_BACKEND_DL ON  CACHE BOOL "" FORCE)
set(GGML_NATIVE                OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    # One CPU library per ARM generation; ggml loads the fastest one this phone supports.
    set(GGML_CPU_ALL_VARIANTS  ON  CACHE BOOL "" FORCE)

    # The GPU library. The NDK has the Vulkan loader and shader compiler, but not the C++ headers.
    set(TRANSCRIBE_VULKAN      ON  CACHE BOOL "" FORCE)
    set(Vulkan_INCLUDE_DIR     ${GPU_HEADERS}/Vulkan-Headers/include CACHE PATH "" FORCE)
    file(GLOB glslc ${CMAKE_ANDROID_NDK}/shader-tools/*/glslc ${CMAKE_ANDROID_NDK}/shader-tools/*/glslc.exe)
    set(Vulkan_GLSLC_EXECUTABLE ${glslc} CACHE FILEPATH "" FORCE)
    set(SPIRV-Headers_DIR      ${CMAKE_CURRENT_SOURCE_DIR}/cmake CACHE PATH "" FORCE)
else()
    # Emulator only: one build with what the emulator's default CPU has. It hides AVX2 and FMA.
    foreach(feature SSE42 AVX F16C)
        set(GGML_${feature}    ON  CACHE BOOL "" FORCE)
    endforeach()
    foreach(feature AVX2 BMI2 FMA)
        set(GGML_${feature}    OFF CACHE BOOL "" FORCE)
    endforeach()
endif()

add_subdirectory(${ENGINE_DIR} engine)
# The engine finds its public headers through CMAKE_SOURCE_DIR, which is this folder here.
target_include_directories(transcribe PRIVATE ${ENGINE_DIR}/include ${ENGINE_DIR}/src)

add_library(handy_jni SHARED handy_jni.cpp)
target_compile_features(handy_jni PRIVATE cxx_std_17)
target_compile_options(handy_jni PRIVATE -Wall -Wextra -fvisibility=hidden)
target_include_directories(handy_jni PRIVATE ${ENGINE_DIR}/include)
target_link_libraries(handy_jni PRIVATE transcribe log)

# Android only packs lib*.so without a version suffix.
set_target_properties(transcribe PROPERTIES NO_SONAME OFF)
foreach(lib transcribe ggml ggml-base)
    set_property(TARGET ${lib} PROPERTY VERSION)
    set_property(TARGET ${lib} PROPERTY SOVERSION)
endforeach()
