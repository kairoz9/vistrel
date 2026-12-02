#!/usr/bin/env bash
# 生成单个 jar 的 per-version changelog。
#
# 正文按 <!-- changelog:en --> / <!-- changelog:zh --> 分段，标记前的内容（标题）
# 所有语言共用；无标记时整篇原样使用（兼容单语 tag）。0.1.0 在标题后补 "Initial release."。
#
# 用法: compose-changelog.sh <version> <release-body.md> <out.md> <en|zh|both>
set -euo pipefail

version="$1"
body="$2"
out="$3"
lang="${4:-both}"

case "$lang" in
  en|zh|both) ;;
  *) echo "unknown language: $lang (expected en, zh or both)" >&2; exit 1 ;;
esac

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
