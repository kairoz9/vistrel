#!/usr/bin/env bash
# 按平台 matrix 并发发布全部 (mc, loader) 组合并汇总逐条结果。
# 用法: PLATFORM=<curseforge|modrinth|bbsmc> MATRIX=<json> VERSION=<version> bash .github/scripts/publish-matrix.sh
set -euo pipefail

platform="${PLATFORM:?}"
version="${VERSION:?}"
matrix="${MATRIX:?}"
parallel="${PARALLEL:-4}"

case "$platform" in
  curseforge)
    project_id="${CURSEFORGE_PROJECT_ID:?}"
    token="${CURSEFORGE_TOKEN:?}"
    mc_publish="${MC_PUBLISH_DIR:?}/dist/index.js"
    ;;
  modrinth)
    project_id="${MODRINTH_PROJECT_ID:?}"
    token="${MODRINTH_TOKEN:?}"
    mc_publish="${MC_PUBLISH_DIR:?}/dist/index.js"
    ;;
  bbsmc)
    project_id="${BBSMC_PROJECT_ID:?}"
    token="${BBSMC_TOKEN:?}"
    ;;
  *) echo "::error::unknown platform: $platform" >&2; exit 1 ;;
esac

if ! jq -e 'type == "array" and length > 0' <<< "$matrix" >/dev/null; then
  echo "::error::$platform matrix 必须为非空 JSON 数组" >&2
  exit 1
fi
if [[ "$platform" != bbsmc && ! -f "$mc_publish" ]]; then
  echo "::error::缺少 pinned mc-publish 入口: $mc_publish" >&2
  exit 1
fi

mkdir -p logs status
while IFS= read -r row; do
  printf 'failed\n' > "status/$(jq -r '.mc' <<< "$row")-$(jq -r '.loader' <<< "$row")"
done < <(jq -c '.[]' <<< "$matrix")

publish_leg() {
  local row="$1"
  local mc loader file game_versions java log status
  mc="$(jq -r '.mc' <<< "$row")"
  loader="$(jq -r '.loader' <<< "$row")"
  file="$(jq -r '.file' <<< "$row")"
  game_versions="$(jq -r '.["game-versions"]' <<< "$row")"
  java="$(jq -r '.java' <<< "$row")"
  log="logs/${mc}-${loader}.log"
  status="status/${mc}-${loader}"

  if [[ "$platform" = bbsmc ]]; then
    if node .github/scripts/publish-bbsmc.mjs \
        --version "$version" \
        --mc "$mc" \
        --loader "$loader" \
        --pattern "$file" \
        --game-versions "$game_versions" \
        --changelog changelogs/changelog-zh.md >"$log" 2>&1; then
      printf 'ok\n' > "$status"
    else
      printf 'failed\n' > "$status"
    fi
    return
  fi

  local -a env_args=(
    "INPUT_FILES=dist/${file}"
    "INPUT_VERSION=$version"
    "INPUT_VERSION-TYPE=release"
    "INPUT_LOADERS=$loader"
    "INPUT_ENVIRONMENT=client"
    "INPUT_GAME-VERSIONS=$game_versions"
    "INPUT_CHANGELOG-FILE=changelogs/changelog-en.md"
    "INPUT_GAME-VERSION-FILTER=releases"
    "INPUT_RETRY-ATTEMPTS=2"
    "INPUT_RETRY-DELAY=10000"
    "INPUT_FAIL-MODE=fail"
    "GITHUB_OUTPUT=/dev/null"
  )
  if [[ "$platform" = curseforge ]]; then
    env_args+=(
      "INPUT_CURSEFORGE-ID=$project_id"
      "INPUT_CURSEFORGE-TOKEN=$token"
      "INPUT_NAME="
      "INPUT_JAVA=$java"
    )
  else
    env_args+=(
      "INPUT_MODRINTH-ID=$project_id"
      "INPUT_MODRINTH-TOKEN=$token"
      "INPUT_NAME=Vistrel ${version} (${loader} ${mc})"
      "INPUT_MODRINTH-FEATURED=false"
      "INPUT_MODRINTH-UNFEATURE-MODE=subset"
    )
  fi

  if env "${env_args[@]}" node "$mc_publish" >"$log" 2>&1; then
    printf 'ok\n' > "$status"
  else
    printf 'failed\n' > "$status"
  fi
}

running=0
while IFS= read -r row; do
  publish_leg "$row" &
  running=$((running + 1))
  if (( running >= parallel )); then
    wait -n || true
    running=$((running - 1))
  fi
done < <(jq -c '.[]' <<< "$matrix")
wait || true

total="$(jq 'length' <<< "$matrix")"
failed=0
while IFS= read -r row; do
  mc="$(jq -r '.mc' <<< "$row")"
  loader="$(jq -r '.loader' <<< "$row")"
  if [ "$(cat "status/${mc}-${loader}")" = ok ]; then
    echo "::notice::${platform} ${mc} ${loader} 成功"
  else
    echo "::error::${platform} ${mc} ${loader} 发布失败"
    cat "logs/${mc}-${loader}.log"
    failed=$((failed + 1))
  fi
done < <(jq -c '.[]' <<< "$matrix")
echo "::notice::${platform} 完成：${total} 条中 $((total - failed)) 成功，${failed} 失败"
(( failed == 0 ))
