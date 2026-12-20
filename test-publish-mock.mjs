#!/usr/bin/env node
// 用本地 mock GitHub API 跑发布脚本，验证整条链路（APK + 解析内核 + 匿名读回校验）。
// 用法：node test-publish-mock.mjs
import http from "node:http";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";

const SCRIPT = path.join(path.dirname(new URL(import.meta.url).pathname), "publish-update.mjs");
const REAL_DIR = "/sdcard/Download/DSH-Go";

function readBody(req) {
  return new Promise((res, rej) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => res(Buffer.concat(chunks)));
    req.on("error", rej);
  });
}

function makeServer(state) {
  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, "http://x");
    const p = url.pathname;
    const send = (code, obj, raw) => {
      const body = raw ?? Buffer.from(JSON.stringify(obj ?? {}));
      res.writeHead(code, {
        "Content-Type": raw ? "application/octet-stream" : "application/json",
        "Content-Length": body.length,
      });
      res.end(body);
    };
    const body = ["POST", "PUT", "PATCH"].includes(req.method) ? await readBody(req) : Buffer.alloc(0);

    // 建仓库
    if (req.method === "POST" && p === "/user/repos") {
      const cfg = JSON.parse(body.toString());
      state.repo = {
        full_name: `${state.owner}/${cfg.name}`,
        name: cfg.name,
        default_branch: "main",
        private: !!cfg.private,
      };
      state.branch = "main";
      return send(201, state.repo);
    }
    if (req.method === "GET" && (p === "/user" || p === "/user/")) return send(200, { login: state.owner });

    // raw.githubusercontent.com 模拟：/raw/{owner}/{repo}/{branch}/{file}
    const rawMatch = p.match(/^\/raw\/([^/]+)\/([^/]+)\/([^/]+)\/(.+)$/);
    if (rawMatch && req.method === "GET") {
      const f = state.files[rawMatch[4]];
      if (!f || rawMatch[3] !== state.branch) return send(404, null, Buffer.from("404: Not Found"));
      return send(200, null, f);
    }

    // 资产上传 / 下载（不在 /repos 下）
    if (p === "/upload" && req.method === "POST") {
      const name = url.searchParams.get("name") || "BiliParser.apk";
      // 同名资产重复上传要 422（GitHub 真实行为），逼发布脚本先删再传
      if ((state.release.assets || []).some((a) => a.name === name)) {
        return send(422, { message: "already_exists" });
      }
      const bytes = Buffer.from(body);
      state.apkByName[name] = bytes;
      const asset = {
        id: state.assetId++,
        name,
        size: bytes.length,
        browser_download_url: `http://127.0.0.1:${state.port}/dl/${name}?c=${state.assetId}`,
      };
      state.release.assets.push(asset);
      return send(201, asset);
    }
    const dlMatch = p.match(/^\/dl\/(.+)$/);
    if (dlMatch && req.method === "GET") {
      const bytes = state.apkByName[dlMatch[1]];
      if (!bytes) return send(404, null, Buffer.from("404: Not Found"));
      return send(200, null, bytes);
    }

    const repoMatch = p.match(/^\/repos\/([^/]+)\/([^/]+)(\/.*)?$/);
    if (!repoMatch) return send(404, { message: "Not Found" });
    if (!state.repo) return send(404, { message: "Not Found" });
    const owner = repoMatch[1];
    const name = repoMatch[2];
    const rest = repoMatch[3] || "";

    if (p === `/repos/${owner}/${name}` && req.method === "GET") return send(200, state.repo);

    // contents API（只处理仓库根目录文件）
    const cm = p.match(new RegExp(`^/repos/${owner}/${name}/contents/(.+)$`));
    if (cm) {
      const file = cm[1];
      if (req.method === "GET") {
        const f = state.files[file];
        if (!f || url.searchParams.get("ref") !== state.branch) return send(404, { message: "Not Found" });
        return send(200, { sha: "sha-" + file, content: f.toString("base64") });
      }
      if (req.method === "PUT") {
        const cfg = JSON.parse(body.toString());
        const target = cfg.branch || state.repo.default_branch;
        if (target !== state.branch) return send(422, { message: "branch not found" });
        state.files[file] = Buffer.from(cfg.content, "base64");
        return send(200, { content: { sha: "sha2-" + file } });
      }
    }

    // 分支
    if (p === `/repos/${owner}/${name}/branches/main` && req.method === "GET")
      return state.branch === "main"
          ? send(200, { name: "main", commit: { sha: "sha-main" } })
          : send(404, { message: "Branch not found" });
    const branchGet = p.match(new RegExp(`^/repos/${owner}/${name}/branches/([^/]+)$`));
    if (branchGet && req.method === "GET") {
      if (branchGet[1] !== state.repo.default_branch) return send(404, { message: "Branch not found" });
      return send(200, { name: branchGet[1], commit: { sha: "sha-def" } });
    }
    if (p === `/repos/${owner}/${name}/git/refs` && req.method === "POST") {
      const cfg = JSON.parse(body.toString());
      state.branch = cfg.ref.replace("refs/heads/", "");
      return send(201, { ref: cfg.ref, object: { sha: cfg.sha } });
    }

    // releases
    const tagMatch = p.match(new RegExp(`^/repos/${owner}/${name}/releases/tags/(.+)$`));
    if (tagMatch && req.method === "GET") {
      if (!state.release || state.release.tag_name !== tagMatch[1]) return send(404, { message: "Not Found" });
      return send(200, state.release);
    }
    if (p === `/repos/${owner}/${name}/releases` && req.method === "POST") {
      const cfg = JSON.parse(body.toString());
      if (state.release && state.release.tag_name === cfg.tag_name) return send(422, { message: "already_exists" });
      state.release = {
        id: 1,
        tag_name: cfg.tag_name,
        name: cfg.name,
        upload_url: `http://127.0.0.1:${state.port}/upload{?name,label}`,
        assets: [],
      };
      return send(201, state.release);
    }
    if (p === `/repos/${owner}/${name}/releases/1/assets` && req.method === "GET")
      return send(200, state.release ? state.release.assets : []);
    const assetDel = p.match(new RegExp(`^/repos/${owner}/${name}/releases/assets/(\\d+)$`));
    if (assetDel && req.method === "DELETE") {
      state.release.assets = state.release.assets.filter((a) => String(a.id) !== assetDel[1]);
      return send(204, null, Buffer.alloc(0));
    }

    return send(404, { message: "Not Found " + req.method + " " + p });
  });
  return server;
}

function runPublish(env) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [SCRIPT], { env: { ...process.env, ...env }, cwd: path.dirname(SCRIPT) });
    let out = "";
    child.stdout.on("data", (d) => (out += d));
    child.stderr.on("data", (d) => (out += d));
    child.on("close", (code) => resolve({ code, out }));
  });
}

async function scenario(title, opts) {
  const state = {
    port: 0,
    owner: "hoshino01024",
    repo: opts.repoExists
        ? { full_name: "hoshino01024/BiliParser", name: "BiliParser", default_branch: opts.defaultBranch || "main", private: !!opts.private }
        : null,
    branch: opts.repoExists ? opts.defaultBranch || "main" : null,
    files: {},
    release: null,
    apkByName: {},
    assetId: 1,
  };
  const server = makeServer(state);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  state.port = server.address().port;

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "pub-" + Date.now() + "-"));
  // 内核文件名带版本号，从 core.json 里取，别写死
  const coreMetaFile = path.join(REAL_DIR, "core.json");
  const dexName = fs.existsSync(coreMetaFile)
    ? path.basename(JSON.parse(fs.readFileSync(coreMetaFile, "utf8")).url)
    : "core-v1.dex";
  for (const f of ["BiliParser.apk", "update.json", "core.json", dexName]) {
    if (fs.existsSync(path.join(REAL_DIR, f))) fs.copyFileSync(path.join(REAL_DIR, f), path.join(dir, f));
  }

  const env = {
    GITHUB_TOKEN: "ghp_test",
    GITHUB_API: `http://127.0.0.1:${state.port}`,
    RAW_BASE: `http://127.0.0.1:${state.port}/raw`,
    REPO: "hoshino01024/BiliParser",
    DIR: dir,
  };
  const first = await runPublish(env);
  const second = await runPublish(env);
  server.close();

  const problems = [];
  const localManifest = JSON.parse(fs.readFileSync(path.join(REAL_DIR, "update.json"), "utf8"));
  const corePath = path.join(REAL_DIR, "core.json");
  const localCore = fs.existsSync(corePath)
    ? JSON.parse(fs.readFileSync(corePath, "utf8")) : null;
  const remote = state.files["update.json"] ? JSON.parse(state.files["update.json"].toString()) : null;
  const remoteCore = state.files["core.json"] ? JSON.parse(state.files["core.json"].toString()) : null;

  if (first.code !== 0) problems.push(`首次发布退出码 ${first.code}`);
  if (second.code !== 0) problems.push(`重复发布退出码 ${second.code}`);
  if (!remote) problems.push("远端没有 update.json");
  else {
    if (remote.versionCode !== localManifest.versionCode) problems.push("versionCode 不对：" + remote.versionCode);
    if (remote.versionName !== localManifest.versionName) problems.push("versionName 不对：" + remote.versionName);
    if (!/\/dl\/BiliParser(-v\d+)?\.apk/.test(remote.apkUrl)) problems.push("apkUrl 不是资产地址");
    // 清单必须带签名：App 端用内置公钥验签，没签名会被直接拒绝更新
    if (!remote.sig) problems.push("远端 update.json 没有签名（App 会拒绝）");
  }
  if (!remoteCore) problems.push("远端没有 core.json");
  else {
    if (remoteCore.coreVersion !== localCore.coreVersion) problems.push("coreVersion 不对：" + remoteCore.coreVersion);
    if (remoteCore.sha256 !== localCore.sha256) problems.push("core sha256 不一致");
    if (!/\/raw\/.+\/core-v\d+\.dex$/.test(remoteCore.url)) problems.push("内核 url 不对：" + remoteCore.url);
    // 内核清单同样必须签名（它要被动态加载执行）
    if (!remoteCore.sig) problems.push("远端 core.json 没有签名（App 会拒绝加载内核）");
  }
  if (!state.files[dexName]) problems.push("远端没有 " + dexName);
  else if (createHash("sha256").update(state.files[dexName]).digest("hex") !== localCore.sha256)
    problems.push("远端内核文件哈希与清单不符");
  if (opts.repoExists && opts.defaultBranch === "master" && state.branch !== "main")
    problems.push("默认 master 时没补 main");

  if (!/匿名验证通过/.test(first.out)) problems.push("首次发布匿名验证没通过");
  if (!/解析内核已发布 v\d+/.test(first.out)) problems.push("首次发布没有发布内核");
  if (!/Release 已存在，复用/.test(second.out)) problems.push("重复发布没有复用 Release");
  if (!/已删除旧资产/.test(second.out)) problems.push("重复发布没有替换旧资产");

  console.log(`\n=== ${title} ===`);
  console.log(problems.length ? "❌ " + problems.join("；") : "✅ 通过");
  if (problems.length) {
    console.log(first.out.slice(-1200));
    console.log("--- second ---");
    console.log(second.out.slice(-600));
  } else {
    console.log(first.out.trim().split("\n").map((l) => "  " + l).join("\n"));
  }
  fs.rmSync(dir, { recursive: true, force: true });
  return problems.length === 0;
}

const results = [];
results.push(await scenario("A) 已有公开仓库、默认 main、首次 + 重复发布", { repoExists: true, defaultBranch: "main" }));
results.push(await scenario("B) 仓库不存在 → 自动创建公开仓库", { repoExists: false }));
results.push(await scenario("C) 仓库默认分支是 master → 自动补 main", { repoExists: true, defaultBranch: "master" }));

console.log("\n总体：", results.every(Boolean) ? "✅ 全部通过" : "❌ 有失败");
process.exit(results.every(Boolean) ? 0 : 1);
