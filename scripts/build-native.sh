#!/usr/bin/env bash
# 编译自研音频 C wrapper（tela_audio），静态内嵌 Opus / libsoxr / Speex+SpeexDSP / LAME / minimp3。
# 支持 Linux、macOS 与 Windows（w64devkit MinGW / MSVC，Git Bash 环境）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="${BUILD_DIR:-$ROOT/native/build}"
CACHE_DIR="${TA_DEPS_CACHE_DIR:-}"

OS_NAME="$(uname -s)"
IS_WIN=0
case "$OS_NAME" in
  MINGW*|MSYS*|CYGWIN*) IS_WIN=1 ;;
esac

# Windows 下若找不到 cmake/gcc，自动探测常见 w64devkit 安装位置（也可设 W64DEVKIT_HOME）
if [ "$IS_WIN" = "1" ]; then
  find_w64() {
    for cand in \
      "${W64DEVKIT_HOME:-}" \
      "$(cygpath -u "${USERPROFILE:-}" 2>/dev/null || echo '')/Softwares/w64devkit" \
      "/c/Users/${USERNAME:-}/Softwares/w64devkit" \
      "/d/Softwares/w64devkit" \
      "/c/w64devkit"
    do
      if [ -n "$cand" ] && [ -x "$cand/bin/gcc.exe" ]; then
        echo "$cand"
        return 0
      fi
    done
    return 1
  }
  if ! command -v cmake >/dev/null 2>&1 || ! command -v gcc >/dev/null 2>&1; then
    W64_DIR="$(find_w64 || true)"
    if [ -n "$W64_DIR" ]; then
      echo "[build-native] 使用 w64devkit: $W64_DIR"
      export PATH="$W64_DIR/bin:$PATH"
    fi
  fi
fi

if ! command -v cmake >/dev/null 2>&1; then
  echo "错误：找不到 cmake。请安装 CMake，或（Windows）安装 w64devkit 并设置 W64DEVKIT_HOME。" >&2
  exit 1
fi

GENERATOR_ARGS=()
COMPILER_ARGS=()
if [ "$IS_WIN" = "1" ]; then
  # 优先 Ninja，其次 Unix Makefiles（w64devkit / MinGW），都无时用 MSVC 默认生成器
  if command -v ninja >/dev/null 2>&1 && command -v gcc >/dev/null 2>&1; then
    GENERATOR_ARGS=(-G Ninja)
    export CC="${CC:-gcc}"
    COMPILER_ARGS=(-DCMAKE_C_COMPILER_WORKS=TRUE -DCMAKE_C_COMPILER_ID=GNU)
  elif command -v gcc >/dev/null 2>&1 && { command -v mingw32-make >/dev/null 2>&1 || command -v make >/dev/null 2>&1; }; then
    GENERATOR_ARGS=(-G "Unix Makefiles")
    export CC="${CC:-gcc}"
    COMPILER_ARGS=(-DCMAKE_C_COMPILER_WORKS=TRUE -DCMAKE_C_COMPILER_ID=GNU)
  fi
else
  if command -v ninja >/dev/null 2>&1; then
    GENERATOR_ARGS=(-G Ninja)
  fi
fi

JOBS="${JOBS:-8}"
CACHE_ARGS=()
if [ -n "$CACHE_DIR" ]; then
  CACHE_ARGS=("-DTA_DEPS_CACHE_DIR=$CACHE_DIR")
fi
echo "[build-native] 配置 CMake (generator=${GENERATOR_ARGS[*]:-default})..."
cmake -S "$ROOT/native" -B "$BUILD_DIR" \
  ${GENERATOR_ARGS[@]+"${GENERATOR_ARGS[@]}"} \
  ${COMPILER_ARGS[@]+"${COMPILER_ARGS[@]}"} \
  ${CACHE_ARGS[@]+"${CACHE_ARGS[@]}"} \
  -DCMAKE_BUILD_TYPE=Release \
  -Wno-deprecated -Wno-policy

echo "[build-native] 编译 tela_audio..."
cmake --build "$BUILD_DIR" --config Release --parallel "$JOBS"

# 多配置生成器（如 MSVC）输出在 Release/ 子目录，复制一份到 native/build/ 根目录方便 JAR 打包与 dev 加载
if [ -f "$BUILD_DIR/Release/tela_audio.dll" ]; then
  cp "$BUILD_DIR/Release/tela_audio.dll" "$BUILD_DIR/tela_audio.dll"
fi
if [ -f "$BUILD_DIR/Release/test_ta.exe" ]; then
  cp "$BUILD_DIR/Release/test_ta.exe" "$BUILD_DIR/test_ta.exe"
fi

echo "[build-native] 运行原生 C 测试 test_ta..."
if [ "$IS_WIN" = "1" ]; then
  # 确保 Windows 下 test_ta.exe 能找到 tela_audio.dll
  export PATH="$BUILD_DIR:$PATH"
fi
if [ -x "$BUILD_DIR/test_ta" ]; then
  "$BUILD_DIR/test_ta"
elif [ -x "$BUILD_DIR/test_ta.exe" ]; then
  "$BUILD_DIR/test_ta.exe"
elif [ -x "$BUILD_DIR/Release/test_ta.exe" ]; then
  (cd "$BUILD_DIR/Release" && ./test_ta.exe)
else
  echo "错误：未找到 test_ta 可执行文件" >&2
  exit 1
fi

echo "[build-native] 完成。产物位于: $BUILD_DIR"
