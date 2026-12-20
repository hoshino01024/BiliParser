#!/usr/bin/env bash
# 不依赖 Gradle：aapt2 先出 R.java → javac → d8 → 合并 → 签名
# 只构建壳（界面/下载/播放/更新）；解析层另外用 build-core.sh 打成 core.dex 热更。
set -euo pipefail

SDK=/opt/android-sdk
BT=$SDK/build-tools/34.0.0
ANDROID_JAR=$SDK/platforms/android-34/android.jar
REPO=/root/workspace/bili-android
PROJ=$REPO/app
OUT=/root/android/out
KS=/root/android/bili.keystore
PASS_FILE=/root/android/.keystore-pass
if [ -f "$PASS_FILE" ]; then
  STORE_PASS=$(cat "$PASS_FILE")
else
  STORE_PASS=${STORE_PASS:-}
fi
if [ -z "$STORE_PASS" ]; then
  echo "签名口令缺失：请创建 $PASS_FILE（0600）或设置 STORE_PASS" >&2
  exit 1
fi

# 版本单一真值源：AndroidManifest.xml。env 可覆盖（仅用于临时构建），默认从 manifest 读，
# 避免 build.sh 里的硬编码默认值过期后把已发版降级。
MANIFEST="$PROJ/AndroidManifest.xml"
read_version() {
  python3 - "$MANIFEST" "$1" <<'PYV'
import re, sys
s = open(sys.argv[1], encoding='utf-8').read()
key = sys.argv[2]
m = re.search(r'android:%s="([^"]+)"' % key, s)
print(m.group(1) if m else '')
PYV
}
VERSION_CODE=${VERSION_CODE:-$(read_version versionCode)}
VERSION_NAME=${VERSION_NAME:-$(read_version versionName)}
if [ -z "$VERSION_CODE" ] || [ -z "$VERSION_NAME" ]; then
  echo "无法从 $MANIFEST 读取版本号" >&2
  exit 1
fi
CORE_VERSION=${CORE_VERSION:-$(cat "$REPO/core-version.txt" 2>/dev/null || echo 1)}

export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
export PATH=$BT:$PATH
# build-tools 只有 x86_64 原生二进制，用 qemu-user 转译
QEMU="qemu-x86_64-static -L /usr/x86_64-linux-gnu"
AAPT2="$QEMU $BT/aapt2"
ZIPALIGN="$QEMU $BT/zipalign"

rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

echo "[0/7] 生成 CoreVersion.java（内置解析层版本 $CORE_VERSION）"
cat > "$PROJ/src/app/biliparse/CoreVersion.java" <<EOF
package app.biliparse;

/** 内置解析层版本号，由 build.sh 从 core-version.txt 生成，热更内核版本更高时优先用内核。 */
public final class CoreVersion {
    public static final int CORE = $CORE_VERSION;

    private CoreVersion() {
    }
}
EOF

echo "[1/7] aapt2 compile"
$AAPT2 compile --dir "$PROJ/res" -o "$OUT/res.zip"

echo "[2/7] aapt2 link"
$AAPT2 link -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  "$OUT/res.zip" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

# API-24 护栏：--release 11 只约束 JDK 不约束 Android。
# java.time / java.nio.file 是 API 26+ 才有的，javac 照样编过，装到 minSdk=24 的机器上一跑就崩。
if grep -rnE "import java\.(time|nio\.file)|java\.(time|nio\.file)\." "$PROJ/src" --include='*.java' >/dev/null 2>&1; then
  echo "发现 API 26+ 才有的 API（java.time / java.nio.file），minSdk=24 装机必崩：" >&2
  grep -rnE "import java\.(time|nio\.file)|java\.(time|nio\.file)\." "$PROJ/src" --include='*.java' >&2
  exit 1
fi

echo "[3/7] javac（壳：界面 / 下载 / 播放 / 更新 + 内置解析层）"
# 壳源码：app/src 下所有 java（含内置解析层与 model）
# 热更内核源码单独放 app/core-src，只在 build-core.sh 里编译
find "$PROJ/src" -name '*.java' > "$OUT/sources.txt"
find "$OUT/gen" -name '*.java' >> "$OUT/sources.txt"
javac --release 11 -encoding UTF-8 -nowarn \
  -cp "$ANDROID_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "[4/7] d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
d8 --release --min-api 24 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" @"$OUT/classes.txt"

echo "[5/7] 合并 dex"
cd "$OUT"
cp base.apk unsigned.apk
# d8 在方法数超 65536 时会输出 classes2.dex/classes3.dex，必须全部打包，否则运行时 NoClassDefFoundError
# zip 必须加 -X：默认会写入当前 mtime 和 Unix UID/GID extra field，
# 同一份 dex 两次构建会得到不同 sha256（而 update.json 记录了 APK 的 sha256）。
DEX_COUNT=0
for d in dex/classes.dex dex/classes2.dex dex/classes3.dex dex/classes4.dex dex/classes5.dex; do
  [ -f "$d" ] || continue
  cp "$d" .
  # 固定 mtime：用 SOURCE_DATE_EPOCH（默认 2026-01-01），保证可复现
  touch -h -d "@${SOURCE_DATE_EPOCH:-1767225600}" "$(basename "$d")" 2>/dev/null \
    || touch -h -d "2026-01-01 00:00:00 UTC" "$(basename "$d")" 2>/dev/null || true
  zip -q -X -D -j unsigned.apk "$(basename "$d")"
  DEX_COUNT=$((DEX_COUNT + 1))
done
echo "  打包 $DEX_COUNT 个 dex"
$ZIPALIGN -f 4 unsigned.apk aligned.apk

echo "[6/7] 签名"
if [ ! -f "$KS" ]; then
  # 绝不能在这里静默新建 keystore：那会生成一个不同密钥的签名，
  # 全体老用户装不上更新，而且全程零提示。
  echo "签名 keystore 不存在：$KS" >&2
  echo "（从备份恢复它，或用 keytool 手动重建并让老用户重装）" >&2
  exit 1
fi
# 口令走 env: 而不是 pass: —— pass: 会在 /proc/<pid>/cmdline 里明文可见（ps 能看到）。
export STORE_PASS
apksigner sign --ks "$KS" --ks-pass "env:STORE_PASS" --key-pass "env:STORE_PASS" \
  --min-sdk-version 24 --out "$OUT/BiliParser.apk" aligned.apk
apksigner verify --print-certs "$OUT/BiliParser.apk" | head -3

mkdir -p /sdcard/Download/DSH-Go
cp "$OUT/BiliParser.apk" /sdcard/Download/DSH-Go/BiliParser.apk
ls -lh /sdcard/Download/DSH-Go/BiliParser.apk
# 生成更新清单（放到 DSH-Go，和 APK 一起上传到任意静态地址即可）
echo "[7/7] 生成 update.json"
python3 - "$OUT/BiliParser.apk" "$VERSION_CODE" "$VERSION_NAME" <<'PYGEN'
import hashlib, json, os, sys
apk, ver_code, ver_name = sys.argv[1], int(sys.argv[2]), sys.argv[3]
base = os.environ.get("APK_BASE_URL",
    "https://github.com/hoshino01024/BiliParser/releases/download/v%s/BiliParser.apk" % ver_name)
size = os.path.getsize(apk)
sha = hashlib.sha256(open(apk, "rb").read()).hexdigest()
changelog = ""
cl = "/root/workspace/bili-android/CHANGELOG.txt"
if os.path.exists(cl):
    changelog = open(cl, encoding="utf-8").read().strip()
manifest = {
    "versionCode": ver_code,
    "versionName": ver_name,
    "apkUrl": base,
    "size": size,
    "sha256": sha,
    "changelog": changelog,
    "force": False,
}
out = "/sdcard/Download/DSH-Go/update.json"
with open(out, "w", encoding="utf-8") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
print("update.json ->", out, size, "bytes, sha256", sha[:16] + "...")
PYGEN

# 给清单加数字签名：App 端用内置公钥验签，防止「攻击者同时换掉文件和它的 sha256」
SIGN_KEY=${SIGN_KEY:-/root/android/release-signing.key}
if [ -f "$SIGN_KEY" ]; then
  echo "      签名 update.json"
  node /root/workspace/bili-android/sign-manifest.mjs /sdcard/Download/DSH-Go/update.json "$SIGN_KEY" || {
    echo "签名失败：中止（App 会拒绝没有签名的官方清单）"; exit 1; }
else
  echo "      跳过签名（找不到私钥 $SIGN_KEY）"
  echo "      注意：官方源会拒绝未签名的清单，发布前请先跑 gen-signing-key.sh"
fi

# 打个构建时间戳：build-core.sh 用它判断壳 classes 是否比源码旧
# （CoreImpl 会把 CoreApi.API_LEVEL 这种 static final 内联进内核，
#  壳旧了内核就带着旧值，core.json 却是新值 → 加载时被静默拒绝）
date +%s > "$OUT/build-stamp"

echo "BUILD OK  版本 $VERSION_NAME ($VERSION_CODE)，内置内核 v$CORE_VERSION"
