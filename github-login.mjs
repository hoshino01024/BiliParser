#!/usr/bin/env node
// GitHub OAuth Device Flow：申请授权 → 保存 token（0600）。
// 用法：node github-login.mjs [scope]
// 成功：/root/.bili-publish-token 里是 access token，stdout 打印 scope。
import fs from "node:fs";

const CLIENT_ID = process.env.GH_CLIENT_ID || "178c6fc778ccc68e1d6a"; // GitHub CLI 的公开 OAuth app
const SCOPE = process.argv[2] || "public_repo";
const OUT = process.env.TOKEN_FILE || "/root/.bili-publish-token";

async function fetchRetry(url, opts = {}, tries = 4) {
  let last;
  for (let i = 0; i < tries; i++) {
    try {
      return await fetch(url, opts);
    } catch (e) {
      last = e;
      console.error(`网络异常（${e.message}），${2 * (i + 1)}s 后重试`);
      await new Promise((r) => setTimeout(r, 2000 * (i + 1)));
    }
  }
  throw last;
}

// OAuth 错误日志只回显白名单字段，绝不打印 device_code / user_code / access_token。
function safeLog(obj) {
  const out = {};
  if (obj && typeof obj === "object") {
    for (const k of ["status", "error", "error_description"]) {
      if (obj[k] !== undefined) out[k] = obj[k];
    }
  }
  return JSON.stringify(out);
}

const start = await fetchRetry("https://github.com/login/device/code", {
  method: "POST",
  headers: { Accept: "application/json", "Content-Type": "application/json", "User-Agent": "BiliParser-publish" },
  body: JSON.stringify({ client_id: CLIENT_ID, scope: SCOPE }),
});
const code = await start.json();
if (!start.ok || !code.device_code) {
  console.error("申请设备码失败", start.status, safeLog(code));
  process.exit(1);
}
console.log("CODE", code.user_code);
console.log("URL", code.verification_uri);
console.log("等待你在网页上输入授权码…");

let interval = (code.interval || 5) * 1000;
const deadline = Date.now() + (code.expires_in || 900) * 1000;

for (;;) {
  if (Date.now() > deadline) {
    console.error("授权码过期了（15 分钟），重跑一次脚本。");
    process.exit(2);
  }
  await new Promise((r) => setTimeout(r, interval));
  const r = await fetchRetry("https://github.com/login/oauth/access_token", {
    method: "POST",
    headers: { Accept: "application/json", "Content-Type": "application/json", "User-Agent": "BiliParser-publish" },
    body: JSON.stringify({
      client_id: CLIENT_ID,
      device_code: code.device_code,
      grant_type: "urn:ietf:params:oauth:grant-type:device_code",
    }),
  });
  const j = await r.json();
  if (j.access_token) {
    fs.writeFileSync(OUT, j.access_token, { mode: 0o600 });
    fs.chmodSync(OUT, 0o600);
    console.log("TOKEN_SAVED scope=" + (j.scope || SCOPE));
    // 自查：读一下用户和仓库权限
    const u = await fetch("https://api.github.com/user", {
      headers: { Authorization: "Bearer " + j.access_token, "User-Agent": "BiliParser-publish" },
    });
    if (u.ok) {
      const me = await u.json();
      console.log("AUTHENTICATED_AS " + me.login);
    } else {
      console.error("token 写好了，但 /user 请求失败", u.status);
      process.exit(3);
    }
    process.exit(0);
  }
  if (j.error === "authorization_pending") continue;
  if (j.error === "slow_down") {
    interval += 5000;
    continue;
  }
  if (j.error === "expired_token") {
    console.error("授权码过期了，重跑一次脚本。");
    process.exit(2);
  }
  if (j.error === "access_denied") {
    console.error("你点了取消授权，重跑一次脚本再授权。");
    process.exit(4);
  }
  console.error("轮询失败", r.status, safeLog(j));
  process.exit(1);
}
