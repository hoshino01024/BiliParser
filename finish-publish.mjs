// 一次性脚本：APK 已上传且已人工核对 sha256，只补做「切 update.json 指针 + 回读校验」。
// 用法：GITHUB_TOKEN=... REPO=... node finish-publish.mjs
//
// 为什么需要它：publish-update.mjs 在切指针前会匿名下载新资产做校验，
// 网络抖动 / GitHub API 限流时那一步会失败，指针就切不过去（线上还是旧版）。
// 资产本身是好的（sha256 已核对），这里只把剩下的指针步骤做完。
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";
import { signManifestText } from "./sign-manifest.mjs";

const TOKEN = process.env.GITHUB_TOKEN;
const REPO = process.env.REPO || "hoshino01024/BiliParser";
const BRANCH = process.env.BRANCH || "main";
const DIR = process.env.DIR || "/sdcard/Download/DSH-Go";
const API = "https://api.github.com";
if (!TOKEN) {
  console.error("缺少 GITHUB_TOKEN");
  process.exit(1);
}

async function gh(url, opts = {}) {
  for (let i = 0; i < 4; i++) {
    try {
      const r = await fetch(url, {
        ...opts,
        headers: {
          Authorization: "Bearer " + TOKEN,
          Accept: "application/vnd.github+json",
          "User-Agent": "BiliParser-publish",
          ...(opts.headers || {}),
        },
        signal: AbortSignal.timeout(30000),
      });
      const text = await r.text();
      let json = null;
      try { json = JSON.parse(text); } catch {}
      return { status: r.status, json, text };
    } catch (e) {
      console.error("网络失败，重试：", e.message);
      await new Promise((r) => setTimeout(r, 3000 * (i + 1)));
    }
  }
  throw new Error("GitHub API 不可达");
}

const manifestPath = path.join(DIR, "update.json");
const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf-8"));
console.log("待发布：", manifest.versionName, "code", manifest.versionCode);
console.log("apkUrl：", manifest.apkUrl);

// 安全闸：切指针前必须先确认远端资产真的在、且 sha256 对得上。
// 没有这一步的话，这个脚本等于「闭眼切指针」—— 指针一过去，所有用户都会去下那个包。
// publish-update.mjs 已经做过同样的校验；这里再验一次是因为那条路被网络挡了。
const assetUrl = manifest.apkUrl;
let assetOk = false;
for (let i = 0; i < 4; i++) {
  try {
    const r = await fetch(assetUrl, {
      headers: { "User-Agent": "BiliParser-verify", "Cache-Control": "no-cache" },
      redirect: "follow",
      signal: AbortSignal.timeout(30000),
    });
    if (!r.ok) throw new Error("HTTP " + r.status);
    const buf = Buffer.from(await r.arrayBuffer());
    const sha = createHash("sha256").update(buf).digest("hex");
    if (sha !== manifest.sha256) {
      console.error("sha256 不一致：远端", sha, "/ 本地", manifest.sha256);
      process.exit(1);
    }
    console.log("远端资产校验通过（" + buf.length + " 字节）");
    assetOk = true;
    break;
  } catch (e) {
    console.error("资产校验失败，重试：", e.message);
    await new Promise((r) => setTimeout(r, 4000 * (i + 1)));
  }
}
if (!assetOk) {
  console.error("拿不到远端资产，不切指针（切了所有用户都会下坏包）");
  process.exit(1);
}

// 清单要带签名：App 端用内置公钥验签，sha256 与文件同源不足以证明是我们发的
const contentText = signManifestText(manifest);
fs.writeFileSync(manifestPath, contentText);

const contentPath = `${API}/repos/${REPO}/contents/update.json`;
const cur = await gh(`${contentPath}?ref=${BRANCH}`);
const oldB64 = cur.status === 200 && cur.json && cur.json.content ? cur.json.content : null;

const body = {
  message: `release: BiliParser ${manifest.versionName} (${manifest.versionCode})`,
  content: Buffer.from(contentText).toString("base64"),
  branch: BRANCH,
};
if (cur.status === 200 && cur.json && cur.json.sha) body.sha = cur.json.sha;

const put = await gh(contentPath, {
  method: "PUT",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify(body),
});
if (put.status >= 300) {
  console.error("写 update.json 失败 HTTP", put.status, (put.text || "").slice(0, 200));
  process.exit(1);
}
console.log("update.json 已写入");

// 回读校验：版本号 + sha256 + 签名都要对
const back = await gh(`${contentPath}?ref=${BRANCH}`);
if (back.status !== 200) {
  console.error("回读失败 HTTP", back.status);
  process.exit(1);
}
const remote = JSON.parse(Buffer.from(back.json.content, "base64").toString("utf8"));
if (remote.versionCode !== manifest.versionCode || remote.sha256 !== manifest.sha256) {
  console.error("回读不一致 versionCode=" + remote.versionCode);
  // 指针可能指到坏包：把旧的写回去
  if (oldB64) {
    await gh(contentPath, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        message: "rollback: update.json 回读校验失败",
        content: oldB64,
        branch: BRANCH,
      }),
    });
    console.error("已回滚旧清单");
  }
  process.exit(1);
}
if (!remote.sig) {
  console.error("回读的清单没有签名（App 会拒绝）");
  process.exit(1);
}
console.log("回读校验通过：versionCode=" + remote.versionCode + "，签名在位");
console.log("更新源： https://raw.githubusercontent.com/" + REPO + "/main/update.json");
