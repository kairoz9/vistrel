#!/usr/bin/env bash
# 生成单个 jar 的 per-version changelog。
#
# annotated tag 的正文可含语言标记：
#   <!-- changelog:en --> ... <!-- changelog:zh --> ...
# 标记之前的内容（标题）在所有语言里都保留；未写标记时整篇正文原样使用，
# 兼容 v0.1.0 这类单语 tag。
#
# 0.1.0 首版把 "Initial release." 插在标题行之后、正文之前。
#
# 用法: compose-changelog.sh <version> <release-body.md> <out.md> <en|zh|both>
set -euo pipefail

version="$1"
body="$2"
out="$3"
lang="${4:-both}"

tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

if grep -q '^<!-- changelog:' "$body"; then
  # 标记行自身被丢弃；未进入任一语言段的行（如标题）始终保留
  awk -v lang="$lang" '
    /^<!-- changelog:(en|zh) -->$/ {
      section = ($0 ~ /en/) ? "en" : "zh"
      next
    }
    section == "" || lang == "both" || section == lang { print }
  ' "$body" > "$tmp"
else
  cat "$body" > "$tmp"
fi

{
  if [ "$version" = "0.1.0" ]; then
    head -1 "$tmp"
    echo
    echo "Initial release."
    tail -n +2 "$tmp"
  else
    cat "$tmp"
  fi
} > "$out"

echo "changelog: $out ($lang)"
head -5 "$out"
