#!/usr/bin/env bash
# 从 .github/release-matrix.json 派生指定平台的 matrix.include。
# 版本矩阵只在这份 JSON 里维护一处，平台格式差异在此转换。
#
# 用法: release-matrix.sh <curseforge|modrinth|bbsmc>
set -euo pipefail

platform="${1:?usage: release-matrix.sh <curseforge|modrinth|bbsmc>}"
case "$platform" in
  curseforge|modrinth|bbsmc) ;;
  *) echo "unknown platform: $platform" >&2; exit 1 ;;
esac

src="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/release-matrix.json"

jq -c --arg platform "$platform" '
  [
    .[] as $line
    | $line.loaders[] as $loader
    | (($line.overrides // {})[$loader] // {}) as $over
    | {
        mc: $line.mc,
        loader: $loader,
        java: $line.java,
        file: ("vistrel-" + $loader + "-" + $line.mc + "-*.jar"),
        "game-versions":
          (if $platform == "bbsmc"
           then (($over.gameVersions // $line.gameVersions) | tojson)
           else ($over.mavenRange // $line.mavenRange)
           end)
      }
  ]' "$src"
