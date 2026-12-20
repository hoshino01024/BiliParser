#!/usr/bin/env bash
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
echo "[1/4] apt 安装 JDK 17 ..."
apt-get update -qq
apt-get install -y -qq openjdk-17-jdk-headless unzip >/dev/null
java -version 2>&1 | head -1

echo "[2/4] 下载 Android cmdline-tools ..."
mkdir -p /opt/android-sdk/cmdline-tools
cd /opt/android-sdk
if [ ! -d cmdline-tools/latest ]; then
  node -e '
  const fs=require("fs");
  const u="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip";
  fetch(u).then(r=>{if(!r.ok)throw new Error("HTTP "+r.status);return r.arrayBuffer()})
   .then(b=>{fs.writeFileSync("/tmp/cmdline-tools.zip",Buffer.from(b));console.log("downloaded",(b.byteLength/1048576).toFixed(1)+"MB")});
  '
  unzip -q -o /tmp/cmdline-tools.zip -d /opt/android-sdk/cmdline-tools
  mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest
fi

echo "[3/4] 接受 licenses 并安装 SDK 组件 ..."
export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
export ANDROID_HOME=/opt/android-sdk
yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=$ANDROID_HOME --licenses >/dev/null 2>&1 || true
/opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root=$ANDROID_HOME \
  "platform-tools" "platforms;android-34" "build-tools;34.0.0" 2>&1 | tail -5

echo "[4/4] 校验 ..."
ls /opt/android-sdk/platforms/android-34/android.jar
ls /opt/android-sdk/build-tools/34.0.0/ | tr '\n' ' '
echo
echo "DONE"
