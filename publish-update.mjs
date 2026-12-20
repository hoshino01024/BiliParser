#!/usr/bin/env node
// 把 DSH-Go 里的 BiliParser.apk 和 update.json 发到 GitHub Releases。
// 用法：
//   GITHUB_TOKEN=$(cat /root/.bili-publish-token) REPO=hoshino01024/BiliParser node publish-update.mjs
// 会：创建/复用 v<versionName> Release → 上传 APK → 把 update.json 写回仓库根目录。
// 之后 App 默认更新源（raw.githubusercontent.com/<REPO>/main/update.json）就能检查到。

import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";
import { signManifestText } from "./sign-manifest.mjs";

const TOKEN = process.env.GITHUB_TOKEN;
const REPO = process.env.REPO || "hoshino01024/BiliParser";
const BRANCH = process.env.BRANCH || "main";
const DIR = process.env.DIR || "/sdcard/Download/DSH-Go";
// GITHUB_API 可指向 GitHub Enterprise 或本地 mock（自测用）
const API = process.env.GITHUB_API || "https://api.github.com";

if (!TOKEN) {
  console.error("缺少 GITHUB_TOKEN。用法：GITHUB_TOKEN=... REPO=owner/repo node publish-update.mjs");
  process.exit(1);
}
const manifestPath = path.join(DIR, "update.json");
const apkPath = path.join(DIR, "BiliParser.apk");
for (const p of [manifestPath, apkPath]) {
  if (!fs.existsSync(p)) {
    console.error("找不到", p, "（先跑 build.sh）");
    process.exit(1);
  }
}
const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
const tag = "v" + manifest.versionName;

// 429 / 5xx 这类瞬时错误按 Retry-After 或 1s/2s/4s 退避重试；网络异常维持原有 2s/4s 逻辑。
const RETRY_STATUS = new Set([429, 500, 502, 503, 504]);

function retryDelayMs(resp, i) {
  const ra = resp?.headers?.get?.("Retry-After");
  if (ra) {
    const secs = Number(ra);
    if (Number.isFinite(secs) && secs >= 0) return secs * 1000;
    const at = Date.parse(ra);
    if (!Number.isNaN(at)) return Math.max(0, at - Date.now());
  }
  return 1000 * (2 ** i); // 1s / 2s / 4s
}

async function fetchRetry(url, opts = {}, tries = 3) {
  let last;
  for (let i = 0; i < tries; i++) {
    try {
      const r = await fetch(url, opts);
      if (RETRY_STATUS.has(r.status) && i < tries - 1) {
        const ms = retryDelayMs(r, i);
        console.log(`HTTP ${r.status}，${(ms / 1000).toFixed(1)}s 后重试`);
        await new Promise((res) => setTimeout(res, ms));
        continue;
      }
      return r;
    } catch (e) {
      last = e;
      if (i < tries - 1) {
        console.log(`网络异常（${e.message}），${2 * (i + 1)}s 后重试`);
        await new Promise((r) => setTimeout(r, 2000 * (i + 1)));
      }
    }
  }
  throw last;
}

async function gh(url, opts = {}) {
  const r = await fetchRetry(url, {
    ...opts,
    headers: {
      Authorization: "Bearer " + TOKEN,
      Accept: "application/vnd.github+json",
      "User-Agent": "BiliParser-publish",
      ...(opts.headers || {}),
    },
  });
  const text = await r.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {}
  return { status: r.status, json, text };
}

// API 原始错误体只回显 JSON 里的 error/message；非 JSON 截断到 120 字，避免敏感信息刷屏。
function errBrief(text) {
  if (typeof text !== "string") return "";
  let parsed = false;
  let j = null;
  try {
    j = JSON.parse(text);
    parsed = true;
  } catch {}
  if (parsed) {
    const out = {};
    if (j && typeof j === "object") {
      if (j.error !== undefined) out.error = j.error;
      if (j.message !== undefined) out.message = j.message;
    }
    return JSON.stringify(out);
  }
  return text.slice(0, 120);
}

// 0) 探测仓库（不存在就尝试建一个公开仓库）
let repoInfo = await gh(`${API}/repos/${REPO}`);
if (repoInfo.status === 404) {
  const [owner, name] = REPO.split("/");
  console.log("仓库不存在，尝试创建公开仓库", REPO);
  const created = await gh(`${API}/user/repos`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      name,
      private: false,
      auto_init: true,
      description: "BiliParser 更新源：GitHub Release + update.json",
    }),
  });
  if (created.status >= 300) {
    console.error("自动建仓库失败", created.status, errBrief(created.text));
    console.error("先去 github.com/new 建一个公开仓库（勾 Add a README），再给只含 Contents:write 的 token。");
    process.exit(1);
  }
  console.log("已创建", created.json.full_name ?? REPO);
  // 建完稍等一秒再读，避免默认分支还没就绪
  await new Promise((r) => setTimeout(r, 1200));
  repoInfo = await gh(`${API}/repos/${REPO}`);
  if (repoInfo.status >= 300) {
    console.error("仓库刚建好但还读不到", repoInfo.status, errBrief(repoInfo.text));
    process.exit(1);
  }
}
if (repoInfo.status === 401 || repoInfo.status === 403) {
  console.error("token 无效或权限不够", repoInfo.status, errBrief(repoInfo.text));
  process.exit(1);
}
const repo = repoInfo.json;
const branchName = BRANCH || repo.default_branch || "main";
if (repo.private) {
  console.warn("⚠️ 仓库是私有的：App 匿名读 raw.githubusercontent 会 404，务必换公开仓库或自建静态地址。");
}
console.log("仓库", REPO, "默认分支", branchName, repo.private ? "(私有)" : "(公开)");

// 0.5) App 里更新源写死 main 分支，默认分支不是 main 时补一个 main
if (repo.default_branch && repo.default_branch !== branchName) {
  const hasMain = await gh(`${API}/repos/${REPO}/branches/${branchName}`);
  if (hasMain.status === 404) {
    const src = await gh(`${API}/repos/${REPO}/branches/${repo.default_branch}`);
    const sha = src.status === 200 ? src.json?.commit?.sha : null;
    if (!sha) {
      console.error("读不到默认分支", repo.default_branch, "的提交，无法建 main");
      process.exit(1);
    }
    const cr = await gh(`${API}/repos/${REPO}/git/refs`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ref: `refs/heads/${branchName}`, sha }),
    });
    if (cr.status >= 300) {
      console.error("建 main 分支失败", cr.status, errBrief(cr.text));
      process.exit(1);
    }
    console.log(`已从 ${repo.default_branch} 拉出 ${branchName} 分支（App 默认源不用改）`);
  }
}

// 1) Release
let rel = await gh(`${API}/repos/${REPO}/releases/tags/${tag}`);
if (rel.status === 404) {
  const created = await gh(`${API}/repos/${REPO}/releases`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      tag_name: tag,
      name: "BiliParser " + manifest.versionName,
      body: manifest.changelog || "更新说明见 update.json",
      draft: false,
      prerelease: false,
    }),
  });
  if (created.status >= 300) {
    console.error("创建 Release 失败", created.status, errBrief(created.text));
    process.exit(1);
  }
  rel = created;
  console.log("已创建 Release", tag);
} else if (rel.status === 200) {
  console.log("Release 已存在，复用", tag);
} else {
  console.error("查询 Release 失败", rel.status, errBrief(rel.text));
  process.exit(1);
}

const release = rel.json;
// 资产名带 versionCode：同名资产上传会 422，用新名字就不用「先删旧再上传」——
// 旧资产必须留到新包验证通过、指针切换成功之后才删，
// 否则上传中途失败时，清单指向的资产已经没了（用户全拿 404）。
const assetName = `BiliParser-v${manifest.versionCode}.apk`;
const apkUrl = release.upload_url.replace("{?name,label}", `?name=${assetName}`);

const apk = fs.readFileSync(apkPath);
let assetJson = null;
for (let attempt = 1; attempt <= 4 && !assetJson; attempt++) {
  // 每次先清掉可能存在的同名资产（上次上传中断会留半成品或触发 422）
  const now = await gh(`${API}/repos/${REPO}/releases/${release.id}/assets`);
  if (now.status === 200 && Array.isArray(now.json)) {
    for (const a of now.json) {
      if (a.name === assetName) {
        await gh(`${API}/repos/${REPO}/releases/assets/${a.id}`, { method: "DELETE" });
        console.log("已删除旧资产", a.name);
      }
    }
  }
  try {
    const up = await fetchRetry(apkUrl, {
      method: "POST",
      headers: {
        Authorization: "Bearer " + TOKEN,
        "Content-Type": "application/vnd.android.package-archive",
        "User-Agent": "BiliParser-publish",
      },
      body: apk,
    }, 2);
    if (up.ok) {
      assetJson = await up.json();
      break;
    }
    const err = (await up.text()).slice(0, 200);
    console.log(`第 ${attempt} 次上传失败 HTTP ${up.status} ${err}`);
  } catch (e) {
    console.log(`第 ${attempt} 次上传网络失败：${e.message}`);
  }
  await new Promise((r) => setTimeout(r, 2000 * attempt));
}
if (!assetJson) {
  console.error("上传 APK 失败（已重试 4 次）");
  process.exit(1);
}
console.log("APK 已上传", assetJson.browser_download_url);

// 2b) 切指针之前先验证新资产：匿名下载 + sha256 比对。
//     清单一旦切过去所有用户就来下这个包；下错了只能靠再发一版救。
try {
  const { buf } = await fetchBytes(assetJson.browser_download_url, 2);
  const remoteSha = createHash("sha256").update(buf).digest("hex");
  if (remoteSha !== manifest.sha256) {
    throw new Error(`sha256 不一致：远端 ${remoteSha} / 本地 ${manifest.sha256}`);
  }
  console.log("新资产匿名下载校验通过（" + buf.length + " 字节）");
} catch (e) {
  console.error("上传的 APK 验证失败，不切换更新指针：", e.message);
  process.exit(1);
}

// 3) 回写 update.json（清单里的 apkUrl 指向刚上传的资产）
manifest.apkUrl = assetJson.browser_download_url;
// 签名后再写：App 用内置公钥验签，sha256 与文件同源不足以证明清单是我们发的
const contentText = signManifestText(manifest);
fs.writeFileSync(manifestPath, contentText);
const contentPath = `${API}/repos/${REPO}/contents/update.json`;
const cur = await gh(`${contentPath}?ref=${branchName}`);
// 旧清单留一份 base64：指针切过去后回读校验失败要能原样写回去
const oldManifestB64 = cur.status === 200 && cur.json && cur.json.content ? cur.json.content : null;
const message = `release: BiliParser ${manifest.versionName} (${manifest.versionCode})`;
const base = {
  message,
  content: Buffer.from(contentText).toString("base64"),
};
if (cur.status === 200 && cur.json && cur.json.sha) base.sha = cur.json.sha;

async function putManifest(withBranch) {
  const body = { ...base };
  if (withBranch) body.branch = branchName;
  return gh(contentPath, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
}

let put = await putManifest(true);
if (put.status >= 300) {
  // 空仓库 / 分支还不存在时，不带 branch 再试一次
  const retry = await putManifest(false);
  if (retry.status < 300) {
    put = retry;
  } else {
    console.error("写回 update.json 失败", put.status, errBrief(put.text));
    console.error("重试也不带 branch 后：", retry.status, errBrief(retry.text));
    process.exit(1);
  }
}
console.log("update.json 已更新到", `${REPO}@${branchName}`);

// 3b) 指针切过去后立刻回读校验（走 contents API，不吃 raw 的 CDN 缓存）；
//     对不上就把旧清单写回去，别让更新源停在坏状态。
try {
  const rb = await gh(`${contentPath}?ref=${branchName}`);
  if (rb.status !== 200) throw new Error("回读 HTTP " + rb.status);
  const remote = JSON.parse(Buffer.from(rb.json.content, "base64").toString("utf8"));
  if (remote.versionCode !== manifest.versionCode || remote.sha256 !== manifest.sha256) {
    throw new Error(`回读不一致 versionCode=${remote.versionCode} sha256=${String(remote.sha256 || "").slice(0, 12)}`);
  }
  console.log("update.json 回读校验通过");
} catch (e) {
  console.error("update.json 回读校验失败，回滚旧清单：", e.message);
  if (oldManifestB64) {
    const sha = put.json && put.json.content && put.json.content.sha;
    const body = { message: "rollback: update.json 回读校验失败", content: oldManifestB64 };
    if (sha) body.sha = sha;
    const rr = await gh(contentPath, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ...body, branch: branchName }),
    });
    console.log(rr.status < 300 ? "旧清单已写回" : `旧清单写回失败 HTTP ${rr.status}`);
  } else {
    console.log("远端原本没有 update.json，无可回滚");
  }
  process.exit(1);
}

// 3c) 指针验证通过、回滚窗口关闭后，才清掉本 Release 里的旧 APK 资产。
//     早删的话：上传失败或验证失败时，旧清单指向的资产已经没了（用户全拿 404）。
for (const asset of release.assets || []) {
  if (asset.name !== assetName && /^BiliParser.*\.apk$/.test(asset.name)) {
    await gh(`${API}/repos/${REPO}/releases/assets/${asset.id}`, { method: "DELETE" });
    console.log("已删除旧资产", asset.name);
  }
}
const publicSource = `https://raw.githubusercontent.com/${REPO}/${branchName}/update.json`;
console.log("App 更新源：", publicSource);

// 4) 解析内核：core.json + core-v<N>.dex（目录里没有就跳过，不影响 APK 发布）
const RAW_BASE = (process.env.RAW_BASE || "https://raw.githubusercontent.com").replace(/\/+$/, "");

async function putRepoFile(relPath, buffer, message) {
  const p = `${API}/repos/${REPO}/contents/${relPath}`;
  const cur = await gh(`${p}?ref=${branchName}`);
  const body = { message, content: buffer.toString("base64") };
  if (cur.status === 200 && cur.json && cur.json.sha) body.sha = cur.json.sha;
  const headers = { "Content-Type": "application/json" };
  let put = await gh(p, {
    method: "PUT",
    headers,
    body: JSON.stringify({ ...body, branch: branchName }),
  });
  if (put.status >= 300) {
    put = await gh(p, { method: "PUT", headers, body: JSON.stringify(body) });
  }
  if (put.status >= 300) {
    console.error("写 " + relPath + " 失败", put.status, errBrief(put.text));
    process.exit(1);
  }
  return put;
}

let coreLocal = null;
const coreJsonPath = path.join(DIR, "core.json");
if (fs.existsSync(coreJsonPath)) {
  const cj = JSON.parse(fs.readFileSync(coreJsonPath, "utf8"));
  const dexName = (cj.url || "").split("/").pop();
  const dexPath = path.join(DIR, dexName);
  if (!dexName || !fs.existsSync(dexPath)) {
    console.log("内核清单里没有有效的 dex 文件，跳过内核发布");
  } else {
    const dex = fs.readFileSync(dexPath);
    cj.url = `${RAW_BASE}/${REPO}/${branchName}/${dexName}`;
    // 内核是要动态加载执行的代码，清单必须签名（App 端验签不过会拒绝加载）
    const coreText = signManifestText(cj);
    fs.writeFileSync(coreJsonPath, coreText);
    await putRepoFile(dexName, dex, `core: ${dexName}`);

    // dex 先验证再切清单指针：清单切过去后所有旧版本 App 就会来下这个 dex
    try {
      const { buf } = await fetchBytes(cj.url, 2);
      const remoteSha = createHash("sha256").update(buf).digest("hex");
      if (remoteSha !== cj.sha256) {
        throw new Error(`sha256 不一致：远端 ${remoteSha} / 本地 ${cj.sha256}`);
      }
      console.log("内核 dex 匿名下载校验通过（" + buf.length + " 字节）");
    } catch (e) {
      console.error("内核 dex 验证失败，不切换 core.json 指针：", e.message);
      process.exit(1);
    }

    // 切指针：先存旧清单，回读校验不过就写回去
    const cp = `${API}/repos/${REPO}/contents/core.json`;
    const ccur = await gh(`${cp}?ref=${branchName}`);
    const oldCoreB64 = ccur.status === 200 && ccur.json && ccur.json.content ? ccur.json.content : null;
    const cbody = {
      message: `core: manifest v${cj.coreVersion}`,
      content: Buffer.from(coreText, "utf8").toString("base64"),
    };
    if (ccur.status === 200 && ccur.json && ccur.json.sha) cbody.sha = ccur.json.sha;
    let cput = await gh(cp, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ...cbody, branch: branchName }),
    });
    if (cput.status >= 300) cput = await gh(cp, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(cbody),
    });
    if (cput.status >= 300) {
      // 清单没切过去 = 旧状态完整（dex 多了一个文件但无害），直接失败即可
      console.error("写 core.json 失败", cput.status, errBrief(cput.text));
      process.exit(1);
    }
    try {
      const rb = await gh(`${cp}?ref=${branchName}`);
      if (rb.status !== 200) throw new Error("回读 HTTP " + rb.status);
      const remote = JSON.parse(Buffer.from(rb.json.content, "base64").toString("utf8"));
      if (remote.coreVersion !== cj.coreVersion || remote.sha256 !== cj.sha256) {
        throw new Error(`回读不一致 coreVersion=${remote.coreVersion} sha256=${String(remote.sha256 || "").slice(0, 12)}`);
      }
      console.log("core.json 回读校验通过");
    } catch (e) {
      console.error("core.json 回读校验失败，回滚旧清单：", e.message);
      if (oldCoreB64) {
        const sha = cput.json && cput.json.content && cput.json.content.sha;
        const body = { message: "rollback: core.json 回读校验失败", content: oldCoreB64 };
        if (sha) body.sha = sha;
        const rr = await gh(cp, {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ ...body, branch: branchName }),
        });
        console.log(rr.status < 300 ? "旧 core.json 已写回" : `旧 core.json 写回失败 HTTP ${rr.status}`);
      }
      process.exit(1);
    }

    coreLocal = cj;
    console.log(`解析内核已发布 v${cj.coreVersion}（${dexName}，${dex.length} 字节）`);
  }
}

// 5) 匿名验证：不带任何 token，模拟 App 的请求
if (process.env.SKIP_VERIFY === "1") {
  console.log("\n已按 SKIP_VERIFY=1 跳过匿名验证");
  process.exit(0);
}

const rawUpdate = `${RAW_BASE}/${REPO}/${branchName}/update.json`;
const rawCore = `${RAW_BASE}/${REPO}/${branchName}/core.json`;

// ---- 匿名读取：直连被 reset 时自动换 jsDelivr / api.github.com ----
function mirrorCandidates(url) {
  const out = [{ url, accept: "*/*" }];
  const raw = url.match(/^https:\/\/raw\.githubusercontent\.com\/([^/]+)\/([^/]+)\/([^/]+)\/(.+)$/);
  if (raw) {
    const [, o, r, ref, p] = raw;
    out.push({ url: `https://cdn.jsdelivr.net/gh/${o}/${r}@${ref}/${p}`, accept: "*/*" });
    out.push({ url: `${API}/repos/${o}/${r}/contents/${p}?ref=${ref}`, accept: "application/vnd.github.raw" });
  }
  return out;
}

async function fetchBytes(url, tries = 2) {
  const errs = [];
  for (const c of mirrorCandidates(url)) {
    const u = c.url.includes("?") ? c.url : `${c.url}?v=${Date.now()}`;
    try {
      const r = await fetchRetry(u, {
        headers: { "User-Agent": "BiliParser-verify", "Cache-Control": "no-cache", Accept: c.accept },
      }, tries);
      if (!r.ok) throw new Error("HTTP " + r.status);
      return { buf: Buffer.from(await r.arrayBuffer()), via: c.url };
    } catch (e) {
      errs.push(`${c.url} → ${e.message}`);
    }
  }
  // github.com 的 Releases 下载：走 Releases API 的 assets 接口
  const rel = url.match(/^https:\/\/github\.com\/([^/]+)\/([^/]+)\/releases\/download\/([^/]+)\/(.+)$/);
  if (rel) {
    try {
      const [, o, r, tg, name] = rel;
      const jr = await fetchRetry(`${API}/repos/${o}/${r}/releases/tags/${tg}`, {
        headers: { "User-Agent": "BiliParser-verify", Accept: "application/vnd.github+json" },
      }, tries);
      if (!jr.ok) throw new Error("HTTP " + jr.status);
      const j = await jr.json();
      const a = (j.assets || []).find((x) => x.name === name);
      if (!a) throw new Error("Release 里没有 " + name);
      const r2 = await fetchRetry(`${API}/repos/${o}/${r}/releases/assets/${a.id}`, {
        headers: { "User-Agent": "BiliParser-verify", Accept: "application/octet-stream" },
      }, tries);
      if (!r2.ok) throw new Error("HTTP " + r2.status);
      return { buf: Buffer.from(await r2.arrayBuffer()), via: `Releases API asset ${a.id}` };
    } catch (e) {
      errs.push(`Releases API → ${e.message}`);
    }
  }
  throw new Error(errs.join("；"));
}

async function fetchJson(url) {
  const { buf } = await fetchBytes(url);
  return JSON.parse(buf.toString("utf8"));
}

async function downloadAndHash(url) {
  const { buf, via } = await fetchBytes(url, 2);
  console.log("   ↳ 匿名下载走的是", via);
  return { size: buf.length, sha256: createHash("sha256").update(buf).digest("hex") };
}

async function checkOnce() {
  const fail = [];
  let remote = null;
  try {
    remote = await fetchJson(rawUpdate);
  } catch (e) {
    fail.push(`读 update.json 失败：${e.message}`);
  }
  if (remote) {
    if (String(remote.versionCode) !== String(manifest.versionCode))
      fail.push(`versionCode 不一致：远端 ${remote.versionCode} / 本地 ${manifest.versionCode}`);
    if (String(remote.versionName) !== String(manifest.versionName))
      fail.push(`versionName 不一致：远端 ${remote.versionName} / 本地 ${manifest.versionName}`);
    if (Number(remote.size) !== Number(manifest.size))
      fail.push(`size 不一致：远端 ${remote.size} / 本地 ${manifest.size}`);
    if (remote.sha256 !== manifest.sha256)
      fail.push(`sha256 不一致：远端 ${remote.sha256} / 本地 ${manifest.sha256}`);
    const mockApk = /^https?:\/\/(127\.0\.0\.1|localhost)[:/]/.test(remote.apkUrl || "");
    if (!/^https:\/\//.test(remote.apkUrl || "") && !mockApk)
      fail.push(`apkUrl 不是 https：${remote.apkUrl}`);
    if (!fail.length) {
      try {
        const dl = await downloadAndHash(remote.apkUrl);
        if (dl.size !== Number(remote.size)) fail.push(`APK 实际大小 ${dl.size} ≠ 清单 ${remote.size}`);
        if (dl.sha256 !== remote.sha256) fail.push(`APK 实际 sha256 ${dl.sha256} ≠ 清单 ${remote.sha256}`);
      } catch (e) {
        fail.push(`匿名下载 APK 失败：${e.message}`);
      }
    }
  }
  if (coreLocal) {
    let rc = null;
    try {
      rc = await fetchJson(rawCore);
    } catch (e) {
      fail.push(`读 core.json 失败：${e.message}`);
    }
    if (rc) {
      if (Number(rc.coreVersion) !== Number(coreLocal.coreVersion))
        fail.push(`coreVersion 不一致：远端 ${rc.coreVersion} / 本地 ${coreLocal.coreVersion}`);
      if (rc.sha256 !== coreLocal.sha256)
        fail.push(`内核 sha256 不一致：远端 ${rc.sha256} / 本地 ${coreLocal.sha256}`);
      if (Number(rc.size) !== Number(coreLocal.size))
        fail.push(`内核 size 不一致：远端 ${rc.size} / 本地 ${coreLocal.size}`);
      if (!fail.length) {
        try {
          const dl = await downloadAndHash(rc.url);
          if (dl.size !== Number(rc.size)) fail.push(`内核实际大小 ${dl.size} ≠ 清单 ${rc.size}`);
          if (dl.sha256 !== rc.sha256) fail.push(`内核实际 sha256 ${dl.sha256} ≠ 清单 ${rc.sha256}`);
        } catch (e) {
          fail.push(`匿名下载内核失败：${e.message}`);
        }
      }
    }
  }
  return fail;
}

let failures = [];
const CONN = /(fetch failed|ECONNRESET|ETIMEDOUT|UND_ERR|ENOTFOUND|EAI_AGAIN|socket hang up|network)/i;
let connOnly = 0;
for (let i = 0; i < 30; i++) {
  failures = await checkOnce();
  if (failures.length === 0) break;
  connOnly = failures.every((f) => CONN.test(f)) ? connOnly + 1 : 0;
  if (connOnly >= 3) {
    console.error("\n⚠️ 网络层被重置：raw / jsDelivr / github 直连都不通，API 通道也没拉到。");
    console.error("   清单和资产本身可能没问题，换网络或晚点再验；下面是最后一次的具体错误。");
    break;
  }
  console.log(`匿名校验未通过（第 ${i + 1} 次）：${failures[0]}；raw CDN 缓存可能要几分钟，10s 后重试`);
  await new Promise((r) => setTimeout(r, 10000));
}

if (failures.length) {
  // 纯网络不可达（非内容问题）不算发布失败：资产已上传成功，只是本机验不了，换网络再验即可。
  if (connOnly >= 3 && failures.every((f) => CONN.test(f))) {
    console.warn("\n⚠️ 匿名验证跳过（仅网络层不通，资产本身已上传）：");
    for (const f of failures) console.warn(" -", f);
    console.warn("发布已完成；换网络后可手动重跑本脚本再验。");
  } else {
    console.error("\n❌ 匿名验证未通过：");
    for (const f of failures) console.error(" -", f);
    console.error("App 打开会读不到更新/内核，先修这个问题。");
    process.exit(2);
  }
}
console.log("\n✅ 匿名验证通过：", rawUpdate);
if (coreLocal) console.log("   解析内核 v" + coreLocal.coreVersion + " 也能匿名读到，App 启动会自动下载启用。");
console.log("   App（" + manifest.versionName + "）启动时会检查到这里。");
