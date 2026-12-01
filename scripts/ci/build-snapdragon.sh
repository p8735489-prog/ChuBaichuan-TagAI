#!/usr/bin/env bash
# 在高通官方工具链镜像里编译 llama.cpp（Hexagon NPU + Adreno OpenCL [+ Vulkan]）。
# 镜像：ghcr.io/snapdragon-toolchain/arm64-android（内含 NDK、OpenCL SDK、Hexagon SDK，公开可拉取，无需登录）。
# 用法：由 CI 在容器内执行，工作目录 /workspace 是 llama.cpp 源码。
set -euo pipefail
cd /workspace
cp docs/backend/snapdragon/CMakeUserPresets.json .

# 兼容更多芯片：CPU 部分只要求 ARMv8.2 + dotprod + fp16（预设默认的 i8mm 在旧芯片上会崩）
COMMON=(
  -DANDROID_PLATFORM=android-29
  -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF
  "-DCMAKE_C_FLAGS=-march=armv8.2-a+fp16+dotprod -fvectorize -ffp-model=fast -fno-finite-math-only -D_GNU_SOURCE"
  "-DCMAKE_CXX_FLAGS=-march=armv8.2-a+fp16+dotprod -fvectorize -ffp-model=fast -fno-finite-math-only -D_GNU_SOURCE"
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF
  -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_COMMON=OFF -DLLAMA_CURL=OFF
)

# 只编需要的目标（llama.cpp 新版的 llama-app 依赖 common 生成的头文件，这里不需要）；
# 不用 cmake --install（它会要求所有目标都已编好），改为手动收集 .so 和头文件。
build() { # $1 = 构建目录, 其余 = 额外 cmake 参数
  local dir="$1"; shift
  rm -rf "$dir" pkg
  cmake --preset arm64-android-snapdragon-release -B "$dir" "${COMMON[@]}" "$@"
  local targets=(llama ggml ggml-base ggml-cpu ggml-opencl ggml-hexagon)
  if [[ " $* " == *" -DGGML_VULKAN=ON "* ]]; then targets+=(ggml-vulkan); fi
  cmake --build "$dir" -j"$(nproc)" --target "${targets[@]}"
  # NPU 的 DSP 内核库（libggml-htp-vXX.so）是独立目标，需要单独编；没有它们 NPU 无法启动
  local htp
  htp=$(cmake --build "$dir" --target help | grep -oE 'htp-v[0-9]+[a-z]*' | sort -u || true)
  echo "HTP targets: $htp"
  for t in $htp; do cmake --build "$dir" -j"$(nproc)" --target "$t"; done
  mkdir -p pkg/lib pkg/include
  find "$dir" -name 'lib*.so' -exec cp -f {} pkg/lib/ \;
  cp -f include/*.h ggml/include/*.h pkg/include/
}

# 先尝试带 Vulkan（覆盖非骁龙手机的 GPU）；失败就退回不带 Vulkan 的版本
VK=()
GLSLC=$(ls "$ANDROID_NDK_ROOT"/shader-tools/*/glslc 2>/dev/null | head -1 || true)
if [ -n "$GLSLC" ]; then
  mkdir -p /tmp/vk && cd /tmp/vk
  git clone -q --depth 1 --branch v1.4.309 https://github.com/KhronosGroup/Vulkan-Headers.git vkh || true
  git clone -q --depth 1 --branch vulkan-sdk-1.4.309.0 https://github.com/KhronosGroup/SPIRV-Headers.git spirv || true
  mkdir -p /tmp/vk/spirv-config
  cat > /tmp/vk/spirv-config/SPIRV-HeadersConfig.cmake <<CFG
if(NOT TARGET SPIRV-Headers::SPIRV-Headers)
  add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)
  set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES INTERFACE_INCLUDE_DIRECTORIES "/tmp/vk/spirv/include")
endif()
CFG
  cd /workspace
  if [ -d /tmp/vk/vkh/include ] && [ -d /tmp/vk/spirv/include ]; then
    VK=(-DGGML_VULKAN=ON "-DVulkan_GLSLC_EXECUTABLE=$GLSLC" -DVulkan_INCLUDE_DIR=/tmp/vk/vkh/include -DSPIRV-Headers_DIR=/tmp/vk/spirv-config)
  fi
fi

if [ ${#VK[@]} -gt 0 ] && build build-snap "${VK[@]}"; then
  echo "== 构建完成：Hexagon + OpenCL + Vulkan =="
else
  echo "== 带 Vulkan 的构建失败或不可用，改为 Hexagon + OpenCL =="
  build build-snap
fi
ls pkg/lib
ls pkg/lib | grep -q 'libggml-htp-v' || { echo '!! 没有生成 NPU 的 DSP 库'; exit 1; }
