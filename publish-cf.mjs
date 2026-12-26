#!/usr/bin/env node
// 把本地 BiliParser.apk、内核与签名清单同步到 Cloudflare Pages 项目 starriver
// （api.荃运荟.cn/biliparser/），让国内可以直接检查更新与下载安装包。
//
// 用法：
//   MCP 给的 API Token 存到 /root/workspace/.cf-publish-token（0600），然后：
//   node publish-cf.mjs
// 或：CLOUDFLARE_API_TOKEN=... node publish-cf.mjs
//
// 不会覆盖原站文件：先读线上最新 deployment 的 files manifest，再合并新增文件。

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import { signManifestText } from "./sign-manifest.mjs";

const DIR = process.env.DIR || "/sdcard/Download/DSH-Go";
const TOKEN_FILE = "/root/workspace/.cf-publish-token";
const TOKEN = process.env.CLOUDFLARE_API_TOKEN
  || (fs.existsSync(TOKEN_FILE) ? fs.readFileSync(TOKEN_FILE, "utf8").trim() : "");
if (!TOKEN) {
  console.error("缺少 Cloudflare API Token：请写到 " + TOKEN_FILE + "（0600）或设 CLOUDFLARE_API_TOKEN");
  process.exit(1);
}
const ACCOUNT = "f7753689a0ad96aff2e10bfa1c987cac";
const PROJECT = "starriver";
const BASE = "https://api.荃运荟.cn/biliparser";
const API = "https://api.cloudflare.com/client/v4";

const SLEEP = ms => new Promise(r => setTimeout(r, ms));
async function cf(pathname, opts = {}) {
  let last;
  for (let i = 0; i < 4; i++) {
    try {
      const r = await fetch(API + pathname, {
        ...opts,
        headers: {
          Authorization: "Bearer " + TOKEN,
          Accept: "application/vnd.cloudflare+json",
          ...(opts.headers || {}),
        },
      });
      const t = await r.text();
      let j = null;
      try { j = JSON.parse(t); } catch {}
      if (r.status === 429 || r.status >= 500) {
        console.log(`HTTP ${r.status}，${(i + 1) * 2}s 后重试`);
        await SLEEP(2000 * (i + 1));
        continue;
      }
      if (!r.ok) throw new Error(`HTTP ${r.status} ${t.slice(0, 300)}`);
      return j;
    } catch (e) {
      last = e;
      if (i === 3) throw e;
      console.log("网络异常：" + e.message + "，重试");
      await SLEEP(2000 * (i + 1));
    }
  }
  throw last;
}

const apkPath = path.join(DIR, "BiliParser.apk");
const coreJsonPath = path.join(DIR, "core.json");
const updateJsonPath = path.join(DIR, "update.json");
for (const p of [apkPath, coreJsonPath, updateJsonPath]) {
  if (!fs.existsSync(p)) { console.error("找不到 " + p + "（先跑 build.sh）"); process.exit(1); }
}

const coreManifest = JSON.parse(fs.readFileSync(coreJsonPath, "utf8"));
const dexName = (coreManifest.url || "").split("/").pop();
const dexPath = path.join(DIR, dexName);
if (!dexName || !fs.existsSync(dexPath)) {
  console.error("找不到内核文件 " + dexPath + "（先跑 build-core.sh）");
  process.exit(1);
}

// 生成 Pages 专用清单：apkUrl / core url 指向 api.荃运荟.cn，重新用本机私钥签名
const up = JSON.parse(fs.readFileSync(updateJsonPath, "utf8"));
up.apkUrl = BASE + "/BiliParser.apk";
const core = { ...coreManifest, url: BASE + "/" + dexName };
const upText = signManifestText(up);
const coreText = signManifestText(core);

const files = [
  { path: "/biliparser/BiliParser.apk", buf: fs.readFileSync(apkPath), ct: "application/vnd.android.package-archive" },
  { path: "/biliparser/" + dexName, buf: fs.readFileSync(dexPath), ct: "application/octet-stream" },
  { path: "/biliparser/update.json", buf: Buffer.from(upText, "utf8"), ct: "application/json" },
  { path: "/biliparser/core.json", buf: Buffer.from(coreText, "utf8"), ct: "application/json" },
];
for (const f of files) f.hash = crypto.createHash("md5").update(f.buf).digest("hex");

console.log("准备上传：", files.map(f => `${f.path} (${f.buf.length}B, md5 ${f.hash.slice(0, 8)})`).join("\n  "));

// 1) 取上传 JWT
const tok = await cf(`/accounts/${ACCOUNT}/pages/projects/${PROJECT}/upload-token`);
const jwt = tok.result.jwt;
const jwtHeaders = { Authorization: "Bearer " + jwt, "Content-Type": "application/json" };

// 2) 读线上最新 deployment 的文件清单（保留原站全部文件）
const deps = await cf(`/accounts/${ACCOUNT}/pages/projects/${PROJECT}/deployments`);
const latest = (deps.result || [])[0];
if (!latest) { console.error("找不到线上 deployment"); process.exit(1); }
const detail = await cf(`/accounts/${ACCOUNT}/pages/projects/${PROJECT}/deployments/${latest.id}`);
const oldFiles = detail.result.files || {};
console.log("线上现有文件数：", Object.keys(oldFiles).length);

// 3) 查哪些 hash 还没在 asset store 里
const hashes = [...new Set(files.map(f => f.hash))];
const missing = await cf("/pages/assets/check-missing", {
  method: "POST", headers: jwtHeaders,
  body: JSON.stringify({ hashes }),
});
console.log("check-missing 返回：", JSON.stringify(missing.result).slice(0, 300));
const need = new Set(missing.result?.missing || []);
console.log("需要上传的资产：", need.size, "个");

// 4) 上传资产（base64）。check-missing 在本账号返回空数组但不代表内容已在 asset store，
//    直接上传全部（按 hash 去重，重复上传无害）最稳。
const payload = files.map(f => ({
  key: f.hash,
  value: f.buf.toString("base64"),
  base64: true,
  metadata: { contentType: f.ct },
}));
await cf("/pages/assets/upload", {
  method: "POST", headers: jwtHeaders,
  body: JSON.stringify(payload),
});
console.log("资产已上传", payload.length, "个");

// 5) 注册 hash
await cf("/pages/assets/upsert-hashes", {
  method: "POST", headers: jwtHeaders,
  body: JSON.stringify({ hashes }),
});

// 6) 创建新部署：原站文件 + 新文件
const manifest = {};
for (const [p, h] of Object.entries(oldFiles)) manifest[p.startsWith("/") ? p : "/" + p] = h;
for (const f of files) manifest[f.path] = f.hash;

const form = new FormData();
form.append("manifest", JSON.stringify(manifest));
form.append("commit_message", `release: BiliParser ${up.versionName} (${up.versionCode}) 国内更新源`);
form.append("branch", "main");
const dep = await cf(`/accounts/${ACCOUNT}/pages/projects/${PROJECT}/deployments`, {
  method: "POST", body: form,
});
console.log("新部署已创建：", dep.result?.id, dep.result?.url);

// 7) 等部署完成并匿名核对
for (let i = 0; i < 20; i++) {
  const d = await cf(`/accounts/${ACCOUNT}/pages/projects/${PROJECT}/deployments/${dep.result.id}`);
  const stage = d.result?.latest_stage;
  if (stage?.status === "success") { console.log("部署状态：success"); break; }
  if (stage?.status === "failure") { console.error("部署失败"); process.exit(1); }
  await SLEEP(1500);
}
for (const f of files) {
  const url = `${BASE}/${f.path.replace(/^\/biliparser\//, "")}`;
  try {
    const r = await fetch(url + "?v=" + Date.now(), { signal: AbortSignal.timeout(25000) });
    const buf = Buffer.from(await r.arrayBuffer());
    const sha = crypto.createHash("sha256").update(buf).digest("hex");
    const ok = r.ok && sha === crypto.createHash("sha256").update(f.buf).digest("hex");
    console.log((ok ? "✅" : "❌") + " " + url + " " + r.status + " " + buf.length + "B");
    if (!ok) process.exit(1);
  } catch (e) {
    console.log("⏳ " + url + " 稍后重试核对：" + e.message);
  }
}
console.log("Pages 同步完成！");
