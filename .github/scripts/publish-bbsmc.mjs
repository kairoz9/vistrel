#!/usr/bin/env node
// 上传单个 jar 到 BBSMC（Modrinth 社区分叉，v3 接口与 Modrinth 同构）。
// 上传逻辑放在脚本里，可用 --dry-run 本地验证请求体，不必等 CI 日志。
//
// 用法:
//   node .github/scripts/publish-bbsmc.mjs \
//     --version 0.2.0 --mc 26.3 --loader fabric \
//     --pattern 'vistrel-fabric-26.3-*.jar' \
//     --game-versions '["26.3"]' \
//     --changelog changelog-26.3-fabric.md [--dry-run]

import { readFileSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";

// BBSMC 上的 Fabric API 项目 ID（Modrinth 是 P7dR8mSH，两者不通用）
const FABRIC_API_PROJECT_ID = "csKbPOGD";

function parseArgs(argv) {
  const args = { dist: "dist", api: process.env.BBSMC_API ?? "https://api.bbsmc.net/v3/version" };
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    if (flag === "--dry-run") {
      args.dryRun = true;
      continue;
    }
    if (!flag.startsWith("--")) throw new Error(`unexpected argument: ${flag}`);
    const key = flag.slice(2);
    const value = argv[i + 1];
    if (value === undefined || value.startsWith("--")) throw new Error(`missing value for ${flag}`);
    args[key] = value;
    i += 1;
  }
  return args;
}

function required(args, key) {
  const value = args[key];
  if (!value) throw new Error(`missing required flag --${key}`);
  return value;
}

function globToRegExp(pattern) {
  const escaped = pattern.replace(/[.+^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*");
  return new RegExp(`^${escaped}$`);
}

function resolveJar(dist, pattern) {
  const re = globToRegExp(pattern);
  const matches = readdirSync(dist).filter((name) => re.test(name) && statSync(join(dist, name)).isFile());
  if (matches.length !== 1) {
    throw new Error(`expected exactly one file in ${dist} matching "${pattern}", found ${matches.length}`);
  }
  return matches[0];
}

function buildPayload({ projectId, fileName, version, mc, loader, gameVersions, changelog, loaderLabel }) {
  return {
    project_id: projectId,
    file_parts: [fileName],
    version_number: version,
    version_title: `Vistrel ${version} (${loaderLabel} ${mc})`,
    version_body: changelog,
    dependencies:
      loader === "fabric"
        ? [
            {
              project_id: FABRIC_API_PROJECT_ID,
              version_id: null,
              file_name: null,
              dependency_type: "required",
            },
          ]
        : [],
    release_channel: "release",
    loaders: [loader],
    game_versions: gameVersions,
    environment: "client_only",
    featured: false,
    primary_file: fileName,
    status: "listed",
    disk_only: false,
  };
}

const LOADER_LABEL = { fabric: "Fabric", neoforge: "NeoForge", forge: "Forge" };

async function postWithRetry(api, token, form, attempts = 3) {
  let lastError;
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    try {
      const response = await fetch(api, {
        method: "POST",
        headers: { Authorization: `Bearer ${token}` },
        body: form,
        signal: AbortSignal.timeout(180_000),
      });
      // 429 与 5xx 是暂时性失败，退避后重试；4xx 直接返回交给调用方报错
      if ((response.status === 429 || response.status >= 500) && attempt < attempts) {
        lastError = new Error(`BBSMC responded ${response.status}`);
        await new Promise((resolve) => setTimeout(resolve, attempt * 2_000));
        continue;
      }
      return response;
    } catch (error) {
      lastError = error;
      if (attempt === attempts) break;
      await new Promise((resolve) => setTimeout(resolve, attempt * 2_000));
    }
  }
  throw lastError;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const version = required(args, "version");
  const mc = required(args, "mc");
  const loader = required(args, "loader");
  const pattern = required(args, "pattern");
  const changelogPath = required(args, "changelog");

  const gameVersions = JSON.parse(required(args, "game-versions"));
  if (!Array.isArray(gameVersions) || gameVersions.length === 0) {
    throw new Error("--game-versions must be a non-empty JSON array");
  }

  const projectId = args.project ?? process.env.BBSMC_PROJECT_ID;
  if (!projectId) throw new Error("missing project id: --project or BBSMC_PROJECT_ID");

  const fileName = resolveJar(args.dist, pattern);
  const changelog = readFileSync(changelogPath, "utf8");
  const payload = buildPayload({
    projectId,
    fileName,
    version,
    mc,
    loader,
    gameVersions,
    changelog,
    loaderLabel: LOADER_LABEL[loader] ?? loader,
  });

  if (args.dryRun) {
    console.log(JSON.stringify({ api: args.api, file: fileName, payload }, null, 2));
    return;
  }

  const token = process.env.BBSMC_TOKEN;
  if (!token) throw new Error("missing BBSMC_TOKEN");

  const body = new FormData();
  // data 必须排在文件字段之前，服务端按顺序解析
  body.append("data", JSON.stringify(payload));
  body.append(fileName, new Blob([readFileSync(join(args.dist, fileName))], { type: "application/java-archive" }), fileName);

  const response = await postWithRetry(args.api, token, body);
  const text = await response.text();
  if (!response.ok) {
    throw new Error(`BBSMC responded ${response.status}: ${text}`);
  }

  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new Error(`BBSMC returned non-JSON response: ${text}`);
  }
  if (!parsed.id) throw new Error(`BBSMC response has no version id: ${text}`);

  console.log(`uploaded ${fileName} -> ${parsed.id}`);
}

main().catch((error) => {
  console.error(`::error::${error.message}`);
  process.exit(1);
});
