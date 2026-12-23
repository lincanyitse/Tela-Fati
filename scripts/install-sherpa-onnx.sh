#!/usr/bin/env bash
# 下载 sherpa-onnx 官方 Release 的 Java API 与平台 native jar，直接安装到本地 Maven 仓库
# （写入 <repo>/com/k2fsa/sherpa/onnx/... 坐标与最小 POM，不依赖 mvn 在 PATH，也不触发额外插件下载）。
# 用法: scripts/install-sherpa-onnx.sh [auto|all|win-x64|win-arm64|linux-x64|linux-aarch64|osx-x64|osx-aarch64]
set -euo pipefail

VERSION="${SHERPA_ONNX_VERSION:-2.0.3}"
PLATFORM="${1:-auto}"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*|Windows_NT) OS_PART="win" ;;
  Darwin) OS_PART="osx" ;;
  *) OS_PART="linux" ;;
esac
ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  x86_64|amd64) ARCH_PART="x64" ;;
  aarch64|arm64) ARCH_PART="arm" ;;
  *) ARCH_PART="x64" ;;
esac
if [ "$PLATFORM" = "auto" ]; then
  if [ "$OS_PART" = "win" ]; then
    [ "$ARCH_PART" = "arm" ] && PLATFORM="win-arm64" || PLATFORM="win-x64"
  else
    [ "$ARCH_PART" = "arm" ] && PLATFORM="${OS_PART}-aarch64" || PLATFORM="${OS_PART}-x64"
  fi
fi

if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
  M2_REPO="$MAVEN_REPO_LOCAL"
else
  M2_HOME_WIN="${USERPROFILE:-$HOME}"
  M2_REPO="$HOME/.m2/repository"
  if [ -n "${USERPROFILE:-}" ] && [ ! -d "$M2_REPO" ] && [ -d "$(cygpath -u "$USERPROFILE" 2>/dev/null || echo /nonexistent)" ]; then
    M2_REPO="$(cygpath -u "$USERPROFILE")/.m2/repository"
  fi
fi

CACHE_DIR="${TA_SHERPA_CACHE_DIR:-$HOME/.cache/tela-audio-deps/sherpa}"
mkdir -p "$CACHE_DIR"

# 下载：先直连 github.com，若本机 DNS/网络不可达则用官方 GitHub IP 配合 curl --resolve 直连（保持 TLS 证书校验）
download_file() {
  local url="$1" out="$2"
  if [ -s "$out" ] && [ "$(head -c 2 "$out" 2>/dev/null || true)" = "PK" ]; then
    echo "[sherpa] 使用缓存 $out"
    return 0
  fi
  local tmp="$out.part"
  rm -f "$tmp"
  CURL_BIN="$(command -v curl || echo /usr/bin/curl)"
  if [ -x "/c/WINDOWS/System32/curl.exe" ]; then CURL_BIN="/c/WINDOWS/System32/curl.exe"; fi

  if "$CURL_BIN" -fSL --connect-timeout 8 --max-time 600 -o "$tmp" "$url" 2>/dev/null; then
    if [ "$(head -c 2 "$tmp" 2>/dev/null || true)" = "PK" ]; then mv -f "$tmp" "$out"; return 0; fi
  fi
  rm -f "$tmp"

  echo "[sherpa] 直连 github.com 失败，尝试 --resolve 官方 IP 直连（保留 TLS 校验）..."
  for ip in 20.27.177.113 20.247.166.64 140.82.114.3 140.82.112.3 20.200.245.247; do
    if "$CURL_BIN" -fSL --resolve "github.com:443:$ip" --connect-timeout 6 --max-time 600 -o "$tmp" "$url" 2>/dev/null; then
      if [ -s "$tmp" ] && [ "$(head -c 2 "$tmp" 2>/dev/null || true)" = "PK" ]; then
        mv -f "$tmp" "$out"
        echo "[sherpa] 通过官方 IP $ip 下载成功: $out"
        return 0
      fi
    fi
    rm -f "$tmp"
  done
  echo "错误：无法下载 $url（网络不可达或被重置）。可在可联网环境下载后放入 $out 再重跑。" >&2
  return 1
}

install_artifact() {
  local artifact="$1" file="$2"
  local group_dir="$M2_REPO/com/k2fsa/sherpa/onnx"
  local target_dir="$group_dir/$artifact/$VERSION"
  mkdir -p "$target_dir"
  cp "$file" "$target_dir/$artifact-$VERSION.jar"
  cat > "$target_dir/$artifact-$VERSION.pom" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.k2fsa.sherpa.onnx</groupId>
  <artifactId>$artifact</artifactId>
  <version>$VERSION</version>
  <packaging>jar</packaging>
</project>
EOF
  echo "[sherpa] 已安装到本地仓库: com.k2fsa.sherpa.onnx:$artifact:$VERSION"
}

BASE_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v$VERSION"
JVM_FILE="sherpa-onnx-jvm-$VERSION.jar"
download_file "$BASE_URL/$JVM_FILE" "$CACHE_DIR/$JVM_FILE"
install_artifact "sherpa-onnx-jvm" "$CACHE_DIR/$JVM_FILE"

if [ "$PLATFORM" = "all" ]; then
  PLATFORMS=(win-x64 win-arm64 linux-x64 linux-aarch64 osx-x64 osx-aarch64)
else
  PLATFORMS=("$PLATFORM")
fi
for p in "${PLATFORMS[@]}"; do
  NATIVE_FILE="sherpa-onnx-native-lib-$p-$VERSION.jar"
  download_file "$BASE_URL/$NATIVE_FILE" "$CACHE_DIR/$NATIVE_FILE"
  install_artifact "sherpa-onnx-native-lib-$p" "$CACHE_DIR/$NATIVE_FILE"
done
echo "[sherpa] 完成。"
