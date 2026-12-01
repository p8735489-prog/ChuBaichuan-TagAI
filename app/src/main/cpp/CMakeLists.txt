# 本地推理引擎（llama.cpp）的 JNI 构建脚本。
# llama.cpp 源码在配置阶段按固定 tag 拉取（MIT 许可），不进仓库，避免仓库膨胀。
# 本地调试时可设置 -DFETCHCONTENT_SOURCE_DIR_LLAMA=/path/to/llama.cpp 跳过下载。
cmake_minimum_required(VERSION 3.22)
project(cuellama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# 只要库本身，不要示例、测试、服务端、curl
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

if(ANDROID)
  # arm64：固定到 ARMv8.2 + dotprod（2018 年后的主流芯片都支持）。
  # Kotlin 侧会先检查 /proc/cpuinfo 里有没有 asimddp，没有就不加载本库，避免非法指令崩溃。
  set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod" CACHE STRING "" FORCE)
endif()

# 方式一（CI 优先）：使用高通工具链预编译好的 libllama / libggml*（含 Hexagon NPU、OpenCL），放在 src/main/jniLibs。
# 方式二（兜底）：直接拉 llama.cpp 源码静态编译（CPU + Vulkan）。
set(PREBUILT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
set(PREBUILT_INC "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/include")
if(ANDROID AND EXISTS "${PREBUILT_DIR}/libllama.so" AND EXISTS "${PREBUILT_INC}/llama.h")
  message(STATUS "Using prebuilt llama.cpp (NPU/OpenCL) from ${PREBUILT_DIR}")
  foreach(lib ggml-base ggml llama)
    add_library(${lib} SHARED IMPORTED)
    set_target_properties(${lib} PROPERTIES
      IMPORTED_LOCATION "${PREBUILT_DIR}/lib${lib}.so"
      INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_INC}")
  endforeach()
  target_link_libraries(llama INTERFACE ggml ggml-base)
else()
  include(FetchContent)
  FetchContent_Declare(llama
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG b12845
    GIT_SHALLOW TRUE)
  # GPU（Vulkan）：NDK 自带 glslc 和 libvulkan，但没有 vulkan.hpp，所以单独拉 Khronos 的头文件。
  # 找不到 glslc 时只编 CPU，保证构建不会失败。
  if(ANDROID)
    file(GLOB _glslc "${ANDROID_NDK}/shader-tools/*/glslc")
    if(_glslc)
      list(GET _glslc 0 _glslc0)
      FetchContent_Declare(vkheaders
        GIT_REPOSITORY https://github.com/KhronosGroup/Vulkan-Headers.git
        GIT_TAG v1.4.369
        GIT_SHALLOW TRUE)
      FetchContent_GetProperties(vkheaders)
      if(NOT vkheaders_POPULATED)
        FetchContent_Populate(vkheaders)
      endif()
      # ggml-vulkan 还需要 SPIRV-Headers 的 CMake 配置：拉源码，并放一个空的 Config 让 find_package 通过
      FetchContent_Declare(spirvh
        GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
        GIT_TAG vulkan-sdk-1.4.309.0
        GIT_SHALLOW TRUE)
      set(SPIRV_HEADERS_SKIP_EXAMPLES ON CACHE BOOL "" FORCE)
      set(SPIRV_HEADERS_SKIP_INSTALL ON CACHE BOOL "" FORCE)
      FetchContent_MakeAvailable(spirvh)
      file(WRITE "${CMAKE_BINARY_DIR}/spirv-config/SPIRV-HeadersConfig.cmake" "")
      set(SPIRV-Headers_DIR "${CMAKE_BINARY_DIR}/spirv-config" CACHE PATH "" FORCE)
      set(Vulkan_INCLUDE_DIR "${vkheaders_SOURCE_DIR}/include" CACHE PATH "" FORCE)
      set(Vulkan_GLSLC_EXECUTABLE "${_glslc0}" CACHE FILEPATH "" FORCE)
      set(GGML_VULKAN ON CACHE BOOL "" FORCE)
      message(STATUS "Vulkan GPU backend enabled (glslc: ${_glslc0})")
    else()
      message(STATUS "glslc not found, CPU only")
    endif()
  endif()

  FetchContent_MakeAvailable(llama)

endif()

add_library(cuellama SHARED llama_jni.cpp)
target_link_libraries(cuellama PRIVATE llama)
if(ANDROID)
  target_link_libraries(cuellama PRIVATE log)
endif()
