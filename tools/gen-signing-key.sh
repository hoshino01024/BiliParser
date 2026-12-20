#!/usr/bin/env bash
# 生成发布签名密钥对。
#
# 为什么需要：更新清单的 sha256 和被校验的文件来自同一个服务器，
# 攻破更新源就能同时换掉「文件」和「它的 sha256」，校验形同虚设。
# 数字签名的私钥只在发布机上，App 里只放公钥 —— 攻破服务器也造不出合法签名。
#
# 用法：bash /root/android/gen-signing-key.sh
#
# 生成后：
#   /root/android/release-signing.key   私钥（0600，不进仓库、不进 APK）
#   /root/android/release-signing.pub   公钥
# 换密钥时要把新公钥写进 ManifestSig.java 的 PUBKEY_B64，并重发所有清单。

set -euo pipefail

KEY=/root/android/release-signing.key
PUB=/root/android/release-signing.pub

if [ -f "$KEY" ]; then
  echo "私钥已存在：$KEY"
  echo "要重新生成请先手动删除它（换密钥会让已发布的清单全部失效，需要重发）。"
  exit 1
fi

openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$KEY"
openssl rsa -in "$KEY" -pubout -out "$PUB"
chmod 600 "$KEY"

echo
echo "已生成："
echo "  私钥 $KEY（0600，务必备份，不要提交到仓库）"
echo "  公钥 $PUB"
echo
echo "下一步：把公钥内容写成单行 Base64，填进"
echo "  /root/workspace/bili-android/app/src/app/biliparse/ManifestSig.java 的 PUBKEY_B64"
echo
python3 - "$PUB" <<'PY'
import base64, re, sys
pem = open(sys.argv[1], encoding="utf-8").read()
body = "".join(l for l in pem.splitlines() if "-----" not in l)
b64 = base64.b64encode(base64.b64decode(body)).decode()
print("公钥 Base64（每行 ≤64 字符，直接粘进 Java 字符串）：")
for i in range(0, len(b64), 64):
    print('            + "' + b64[i:i+64] + '"' if i else '            "' + b64[i:i+64] + '"')
PY
