#!/usr/bin/env bash
# 文档规范自检：
#   1. docs/*.md 文件名必须为 README.md 或小写 kebab-case（^[a-z0-9]+(-[a-z0-9]+)*\.md$）。
#   2. 每篇 Markdown 恰有 1 个一级标题（# ...）。
#   3. 所有相对链接（行内链接与图片，忽略代码块/行内代码与 http(s)/mailto/#锚点）指向存在的文件或目录。
#   4. Markdown 文件使用 LF 换行且以换行符结尾。
# 纯 bash + POSIX awk 实现，不依赖 python/node。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

FILES=()
for f in README.md CONTRIBUTING.md CHANGELOG.md CLAUDE.md THIRD_PARTY_NOTICES.md; do
  [ -f "$f" ] && FILES+=("$f")
done
for f in docs/*.md; do
  [ -f "$f" ] && FILES+=("$f")
done

failures=0
report() {
  echo "[docs-check] ERROR: $*" >&2
  failures=$((failures + 1))
}

for f in "${FILES[@]}"; do
  case "$f" in
    docs/README.md) ;;
    docs/*.md)
      base="${f#docs/}"
      if ! printf '%s' "$base" | grep -Eq '^[a-z0-9]+(-[a-z0-9]+)*\.md$'; then
        report "$f 文件名不符合小写 kebab-case 规范（或 README.md）"
      fi
      ;;
  esac

  if LC_ALL=C grep -q $'\r' "$f"; then
    report "$f 含 CRLF 回车符，Markdown 必须统一 LF"
  fi
  if [ -n "$(tail -c 1 "$f")" ]; then
    report "$f 缺少文件末尾换行符"
  fi

  while IFS= read -r line; do
    report "$line"
  done < <(
    awk -v file="$f" '
      function check_links(line,    rest, start, target, endpos, ws, resolved) {
        rest = line
        while ((start = index(rest, "](")) > 0) {
          rest = substr(rest, start + 2)
          endpos = index(rest, ")")
          if (endpos == 0) break
          target = substr(rest, 1, endpos - 1)
          rest = substr(rest, endpos + 1)
          # 去掉可选的 title： [x](url "title")
          ws = index(target, " ")
          if (ws > 0) target = substr(target, 1, ws - 1)
          if (target == "" || target ~ /^#/ || target ~ /^https?:\/\// || target ~ /^mailto:/) continue
          sub(/#.*$/, "", target)
          gsub(/%20/, " ", target)
          if (target == "") continue
          dir = file
          sub(/\/[^\/]*$/, "", dir)
          if (dir == file) dir = "."
          resolved = dir "/" target
          cmd = "test -e \"" resolved "\""
          if (system(cmd) != 0) {
            printf "%s: 死链 -> %s（解析为 %s）\n", file, target, resolved
          }
        }
      }
      /^[ \t]*(```|~~~)/ { in_code = !in_code; next }
      in_code { next }
      /^# / { h1++ }
      {
        line = $0
        gsub(/`[^`]*`/, "", line)
        check_links(line)
      }
      END {
        if (h1 != 1) printf "%s: 一级标题（# ...）数量应为 1，实际为 %d\n", file, h1
      }
    ' "$f"
  )
done

if [ "$failures" -gt 0 ]; then
  echo "[docs-check] 共发现 $failures 个问题。" >&2
  exit 1
fi
echo "[docs-check] 通过：检查 ${#FILES[@]} 个 Markdown 文件，链接与格式规范均符合要求。"
