#!/usr/bin/env node
// 给更新清单（update.json / core.json）加数字签名。
//
// 为什么需要：sha256 和被校验的文件来自同一个服务器，攻破更新源就能同时换掉
// 「文件」和「它的 sha256」，校验等于没做。数字签名的私钥只在发布机上，
// App 里只放公钥 —— 攻破服务器也造不出合法签名。
//
// 清单里多一个 sig 字段：对**去掉 sig 字段后的正文**做 SHA256withRSA 签名，Base64。
// App 侧用同样规则切除 sig 字段再验签（见 ManifestSig.strip），两边必须逐字节一致，
// 所以这里的切除逻辑必须和 ManifestSig.strip 完全一致。
//
// 用法：
//   node sign-manifest.mjs <清单路径> [私钥路径]
// 默认私钥：/root/android/release-signing.key

import fs from "node:fs";
import { execFileSync } from "node:child_process";

const KEY = process.argv[3] || "/root/android/release-signing.key";
const path = process.argv[2];
// 只有当本文件被直接执行时才做参数校验和私钥检查；
// 被 import 时（比如发布脚本里复用 stripSig）不能因为没有参数就退出。
const isMain = import.meta.url === `file://${process.argv[1]}`;
if (isMain) {
  if (!path) {
    console.error("用法：node sign-manifest.mjs <清单路径> [私钥路径]");
    process.exit(1);
  }
  if (!fs.existsSync(KEY)) {
    console.error("找不到私钥：" + KEY);
    process.exit(1);
  }
}

/**
 * 从 JSON 文本里切除 sig 字段，返回剩余正文。
 *
 * 必须和 App 侧 ManifestSig.strip() 逐字节一致：
 * - "sig" 之前吃掉紧邻的逗号和空白
 * - 找到 sig 的字符串值（跳过转义引号）
 * - 之后如果有逗号也一并吃掉
 */
export function stripSig(json) {
  const i = json.indexOf('"sig"');
  if (i < 0) return json;
  const colon = json.indexOf(":", i);
  if (colon < 0) return json;
  const q = json.indexOf('"', colon);
  if (q < 0) return json;
  let p = q + 1;
  while (p < json.length) {
    const ch = json.charAt(p);
    if (ch === "\\") {
      p += 2;
      continue;
    }
    if (ch === '"') break;
    p++;
  }
  if (p >= json.length) return json;
  const valueEnd = p + 1;

  // 后面还有逗号吗？
  let after = valueEnd;
  while (after < json.length && /\s/.test(json.charAt(after))) after++;
  if (after < json.length && json.charAt(after) === ",") {
    // sig 不是最后一个字段：连同后面的逗号一起删，前面的逗号留着当分隔符
    return json.substring(0, i) + json.substring(after + 1);
  }
  // sig 是最后一个字段：删掉前面那个逗号
  let start = i;
  while (start > 0 && /\s/.test(json.charAt(start - 1))) start--;
  if (start > 0 && json.charAt(start - 1) === ",") {
    start--;
    while (start > 0 && /\s/.test(json.charAt(start - 1))) start--;
  }
  return json.substring(0, start) + json.substring(valueEnd);
}

/**
 * 给清单文本签名，把 sig 字段写回。
 * 做法：先按 JSON.stringify(obj, null, 2) 定稿（sig 放最后），
 * 切掉 sig 得到正文，签完再把 sig 追加到末尾 —— 这样正文是稳定的、可重现的。
 */
export function signManifestText(obj) {
  // 先把旧的 sig 去掉，避免重复签名时叠加
  const clean = { ...obj };
  delete clean.sig;
  // sig 放最后，正文就是「除 sig 外的完整 JSON」
  const body = JSON.stringify(clean, null, 2);
  const sig = execFileSync("openssl", [
    "dgst", "-sha256", "-sign", KEY,
  ], { input: Buffer.from(body, "utf8"), maxBuffer: 1 << 20 }).toString("base64");
  const out = { ...clean, sig };
  return JSON.stringify(out, null, 2);
}

export function signManifestFile(file) {
  const obj = JSON.parse(fs.readFileSync(file, "utf8"));
  const text = signManifestText(obj);
  fs.writeFileSync(file, text);
  // 自检：切出来应该正好等于去掉 sig 的那份
  const back = JSON.parse(text);
  delete back.sig;
  const stripped = stripSig(text);
  const expect = JSON.stringify(back, null, 2);
  if (stripped.trim() !== expect.trim()) {
    console.error("签名自检失败：切除后的正文和预期不一致，拒绝写入");
    process.exit(1);
  }
  console.log("已签名：" + file);
  return text;
}

if (isMain && process.argv[2]) {
  signManifestFile(path);
}
