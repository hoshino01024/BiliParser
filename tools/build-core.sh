#!/usr/bin/env bash
# 把解析层编译成 core.dex（热更内核），发布到 update 源根目录。
# 用法：bash /root/android/build-core.sh [内核版本号]
#   内核版本号默认取 bili-android/core-version.txt；要比已装 APK 的内置版本高才会被采用。
# 前提：先跑过 build.sh（壳的 classes 在 /root/android/out/classes，内核编译要引用 model/CoreApi）。
set -euo pipefail

SDK=/opt/android-sdk
BT=$SDK/build-tools/34.0.0
ANDROID_JAR=$SDK/platforms/android-34/android.jar
REPO=/root/workspace/bili-android
PROJ=$REPO/app
OUT=/root/android/out
WORK=$OUT/core-work
CORE_VER=${1:-$(cat "$REPO/core-version.txt" 2>/dev/null || echo 1)}
RAW_BASE=${RAW_BASE:-https://raw.githubusercontent.com/hoshino01024/BiliParser/main}
# 接口版本从 CoreApi.java 单点读取，避免这里和 Java 里的 API_LEVEL 两处硬编码漂移。
CORE_API_JAVA="$PROJ/src/app/biliparse/CoreApi.java"
API_LEVEL=$(python3 - "$CORE_API_JAVA" <<'PYAPI'
import re, sys
p = sys.argv[1]
try:
    s = open(p, encoding="utf-8").read()
except OSError as e:
    sys.stderr.write("读不到 CoreApi.java: %s\n" % e)
    sys.exit(1)
m = re.search(r'\bint\s+API_LEVEL\s*=\s*(\d+)\s*;', s)
if not m:
    sys.stderr.write("在 %s 里找不到形如 'int API_LEVEL = 1;' 的定义\n" % p)
    sys.exit(1)
print(m.group(1))
PYAPI
) || { echo "读取 API_LEVEL 失败，退出" >&2; exit 1; }

export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
export PATH=$BT:$PATH

if [ ! -d "$OUT/classes" ]; then
  echo "先跑 build.sh 生成壳的 classes（内核编译要引用 model 和 CoreApi）" >&2
  exit 1
fi

rm -rf "$WORK"
mkdir -p "$WORK/src/app/biliparse/core" "$WORK/classes" "$WORK/dex"

# 解析层源码：直接复用 app/src 下这些文件，复制到 core 包并改包名
for f in Provider BiliApi KuaishouApi Platforms Net; do
  cp "$PROJ/src/app/biliparse/$f.java" "$WORK/src/app/biliparse/core/"
done
cp "$PROJ/core-src/app/biliparse/core/CoreImpl.java" "$WORK/src/app/biliparse/core/CoreImpl.java"

cat > "$WORK/src/app/biliparse/core/CoreBuild.java" <<EOF
package app.biliparse.core;

/** 热更内核版本号，由 build-core.sh 生成。 */
public final class CoreBuild {
    public static final int VERSION = $CORE_VER;

    private CoreBuild() {
    }
}
EOF

# 改包名 + 补 import（Provider 里 Prefs 已在源码里换成 ParseConfig）
python3 - "$WORK/src" <<'PYPATCH'
import glob, sys, os
root = sys.argv[1]
for f in glob.glob(os.path.join(root, "app/biliparse/core/*.java")):
    s = open(f, encoding="utf-8").read()
    s = s.replace("package app.biliparse;", "package app.biliparse.core;", 1)
    extra = []
    if "import app.biliparse.model.*;" not in s:
        extra.append("import app.biliparse.model.*;")
    if "ParseConfig" in s and "import app.biliparse.ParseConfig;" not in s:
        extra.append("import app.biliparse.ParseConfig;")
    if extra:
        s = s.replace("package app.biliparse.core;",
                      "package app.biliparse.core;\n\n" + "\n".join(extra), 1)
    open(f, "w", encoding="utf-8").write(s)
print("patched", len(glob.glob(os.path.join(root, "app/biliparse/core/*.java"))), "files")
PYPATCH

# 护栏：壳 classes 必须比源码新。
# CoreImpl 会把 CoreApi.API_LEVEL 这类 static final 常量从壳 classes 内联进内核，
# 壳旧了内核就带旧值，而 core.json 按源码写新值 → Engine 加载时静默拒绝，用户只看到"热更没生效"。
STAMP="$OUT/build-stamp"
if [ ! -f "$STAMP" ]; then
  echo "找不到 $STAMP：先跑 bash /root/android/build.sh" >&2
  exit 1
fi
STALE=$(find "$PROJ/src" -name '*.java' -newer "$STAMP" 2>/dev/null | head -3)
if [ -n "$STALE" ]; then
  echo "壳源码比上次构建新，内核会引用到过期的常量/类：" >&2
  echo "$STALE" >&2
  echo "先跑 bash /root/android/build.sh 再构建内核。" >&2
  exit 1
fi

# API-24 护栏：java.time / java.nio.file 是 API 26+ 的，javac 编得过但装机必崩
if grep -rnE "import java\.(time|nio\.file)|java\.(time|nio\.file)\." "$WORK/src" --include='*.java' >/dev/null 2>&1; then
  echo "内核源码用了 API 26+ 才有的 API（java.time / java.nio.file）：" >&2
  grep -rnE "import java\.(time|nio\.file)|java\.(time|nio\.file)\." "$WORK/src" --include='*.java' >&2
  exit 1
fi

echo "[1/3] javac 内核（版本 $CORE_VER）"
javac --release 11 -encoding UTF-8 -nowarn \
  -cp "$ANDROID_JAR:$OUT/classes" \
  -d "$WORK/classes" \
  $(find "$WORK/src" -name '*.java')

echo "[2/3] d8 → core.dex"
find "$WORK/classes" -name '*.class' > "$WORK/classes.txt"
d8 --release --min-api 24 --lib "$ANDROID_JAR" \
  --output "$WORK/dex" @"$WORK/classes.txt"

mkdir -p /sdcard/Download/DSH-Go
cp "$WORK/dex/classes.dex" "/sdcard/Download/DSH-Go/core-v$CORE_VER.dex"

echo "[3/3] 生成 core.json"
python3 - "$WORK/dex/classes.dex" "$CORE_VER" "$API_LEVEL" "$RAW_BASE" <<'PYGEN'
import hashlib, json, os, sys
dex, ver, api, raw = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4].rstrip("/")
dex_name = "core-v%d.dex" % ver
size = os.path.getsize(dex)
sha = hashlib.sha256(open(dex, "rb").read()).hexdigest()
changelog = ""
cl = "/root/workspace/bili-android/core-CHANGELOG.txt"
if os.path.exists(cl):
    changelog = open(cl, encoding="utf-8").read().strip()
manifest = {
    "coreVersion": ver,
    "apiLevel": api,
    "url": raw + "/" + dex_name,
    "size": size,
    "sha256": sha,
    "changelog": changelog,
}
out = "/sdcard/Download/DSH-Go/core.json"
with open(out, "w", encoding="utf-8") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
print(dex_name, "->", size, "bytes, sha256", sha[:16] + "...")
print("core.json ->", out)
PYGEN

# 内核清单同样要签名：它是「要被动态加载执行的代码」的来源
SIGN_KEY=${SIGN_KEY:-/root/android/release-signing.key}
if [ -f "$SIGN_KEY" ]; then
  echo "      签名 core.json"
  node /root/workspace/bili-android/sign-manifest.mjs /sdcard/Download/DSH-Go/core.json "$SIGN_KEY" || {
    echo "签名失败：中止（App 会拒绝没有签名的内核清单）"; exit 1; }
else
  echo "      跳过签名（找不到私钥 $SIGN_KEY）"
fi

ls -lh "/sdcard/Download/DSH-Go/core-v$CORE_VER.dex" /sdcard/Download/DSH-Go/core.json
echo "CORE BUILD OK  v$CORE_VER"
