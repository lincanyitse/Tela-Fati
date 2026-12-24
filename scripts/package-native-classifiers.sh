#!/usr/bin/env bash
# 打包 6 个平台 Maven classifier jar 与全平台合一（all）classifier jar，并做 jar 内容结构自检。
# 输入目录布局约定：<dist>/<platformId>/<tela_audio 动态库>
# 用法：
#   bash scripts/package-native-classifiers.sh <nativeDistDir> [--install]
# 选项：
#   --install  同时安装到本地 Maven 仓库（默认只 package）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ] || [ -z "${1:-}" ]; then
  echo "用法: bash scripts/package-native-classifiers.sh <nativeDistDir> [--install]" >&2
  exit 2
fi

DIST_DIR="$1"
INSTALL_FLAG="${2:-}"

if [ ! -d "$DIST_DIR" ]; then
  echo "错误：native 目录不存在: $DIST_DIR" >&2
  exit 1
fi

PAIRS="windows-x86_64:tela_audio.dll windows-aarch64:tela_audio.dll linux-x86_64:libtela_audio.so linux-aarch64:libtela_audio.so osx-x86_64:libtela_audio.dylib osx-aarch64:libtela_audio.dylib"

for pair in $PAIRS; do
  p="${pair%%:*}"
  lib="${pair#*:}"
  f="$DIST_DIR/$p/$lib"
  if [ ! -s "$f" ]; then
    echo "错误：缺少平台 $p 的原生库文件（或为空）: $f" >&2
    exit 1
  fi
done

# 统一转成绝对路径（Windows Git Bash 下转为 C:/... 供 Maven Java 进程识别）
DIST_ABS="$(cd "$DIST_DIR" && pwd)"
if command -v cygpath >/dev/null 2>&1; then
  DIST_ABS="$(cygpath -m "$DIST_ABS")"
fi

GOAL="package"
if [ "$INSTALL_FLAG" = "--install" ]; then
  GOAL="install"
elif [ -n "$INSTALL_FLAG" ]; then
  echo "错误：未知参数 $INSTALL_FLAG（仅支持 --install）" >&2
  exit 2
fi

cd "$ROOT"
./mvnw -B -ntp -pl tela-fati-codec -am "$GOAL" -DskipTests -Pnative-classifiers "-Dtela.native.dist.dir=$DIST_ABS"

JAR_CMD="$(command -v jar || true)"
if [ -z "$JAR_CMD" ] && [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jar" ]; then
  JAR_CMD="$JAVA_HOME/bin/jar"
fi
if [ -z "$JAR_CMD" ]; then
  echo "错误：找不到 jar 命令（请安装 JDK 或配置 JAVA_HOME）" >&2
  exit 1
fi

TARGET_DIR="$ROOT/tela-fati-codec/target"

for pair in $PAIRS; do
  p="${pair%%:*}"
  lib="${pair#*:}"
  jf="$(ls "$TARGET_DIR"/tela-fati-codec-*-"$p".jar 2>/dev/null | grep -v -- '-sources\|-javadoc' | head -n 1 || true)"
  if [ -z "$jf" ] || [ ! -f "$jf" ]; then
    echo "错误：未生成平台 $p 的 classifier jar" >&2
    exit 1
  fi
  entries="$("$JAR_CMD" tf "$jf")"
  if ! printf '%s\n' "$entries" | grep -Fxq "native/$p/$lib"; then
    echo "自检失败：$(basename "$jf") 缺少 native/$p/$lib" >&2
    exit 1
  fi
  if ! printf '%s\n' "$entries" | grep -q 'io/github/lincanyitse/telafati/codec/.*\.class$'; then
    echo "自检失败：$(basename "$jf") 缺少 Java .class 类文件" >&2
    exit 1
  fi
  for other in $PAIRS; do
    op="${other%%:*}"
    if [ "$op" != "$p" ] && printf '%s\n' "$entries" | grep -Fq "native/$op/"; then
      echo "自检失败：$(basename "$jf") 不应包含其它平台目录 native/$op/" >&2
      exit 1
    fi
  done
  echo "自检通过: $(basename "$jf")"
done

ALL_JAR="$(ls "$TARGET_DIR"/tela-fati-codec-*-all.jar 2>/dev/null | grep -v -- '-sources\|-javadoc' | head -n 1 || true)"
if [ -z "$ALL_JAR" ] || [ ! -f "$ALL_JAR" ]; then
  echo "错误：未生成全平台合一（all）classifier jar" >&2
  exit 1
fi
ALL_ENTRIES="$("$JAR_CMD" tf "$ALL_JAR")"
for pair in $PAIRS; do
  p="${pair%%:*}"
  lib="${pair#*:}"
  if ! printf '%s\n' "$ALL_ENTRIES" | grep -Fxq "native/$p/$lib"; then
    echo "自检失败：all jar 缺少 native/$p/$lib" >&2
    exit 1
  fi
done
if ! printf '%s\n' "$ALL_ENTRIES" | grep -q 'io/github/lincanyitse/telafati/codec/.*\.class$'; then
  echo "自检失败：all jar 缺少 Java .class 类文件" >&2
  exit 1
fi
echo "自检通过: $(basename "$ALL_JAR")（含全部 6 平台 native）"
