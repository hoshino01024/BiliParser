# 离线单测

不依赖 Android 运行时、在本机 JVM 跑的逻辑单测。改了对应源码后复跑一遍。

## 跑法

```bash
cd /root/android/test

# 平台识别（Platforms.detect / firstLink）
sed '/^package /d' /root/workspace/bili-android/app/src/app/biliparse/Platforms.java > Platforms.java
javac -encoding UTF-8 Platforms.java TestPlatforms.java && java TestPlatforms

# 解析历史（History 增删查/去重/上限）
mkdir -p tcls && javac -encoding UTF-8 -cp json.jar -d tcls /root/workspace/bili-android/app/src/app/biliparse/History.java
javac -encoding UTF-8 -cp json.jar:tcls -d tcls TestHistory.java && java -cp tcls:json.jar TestHistory

# 倍速文案（fmtSpeed）
python3 - <<'EOF'
import re
s=open('/root/workspace/bili-android/app/src/app/biliparse/PlayerActivity.java',encoding='utf-8').read()
m=re.search(r'static String fmtSpeed\(float s\) \{.*?\n    \}',s,re.S)
open('FmtSpeed.java','w',encoding='utf-8').write('public class FmtSpeed {\n'+m.group(0)+'\n}')
EOF
javac -encoding UTF-8 FmtSpeed.java TestFmt.java && java TestFmt

# 分享文案里的链接提取（firstLink 的尾部标点裁剪）
sed '/^package /d' /root/workspace/bili-android/app/src/app/biliparse/Platforms.java > Platforms.java
javac -encoding UTF-8 Platforms.java TestFirstLink.java && java TestFirstLink

# Net.s 的 null 安全取值（JSON null / 字面量 "null" / 对象 / 数组 一律当默认值）
# Net 在 app.biliparse 包里且引用 BiliApi.UA，所以这里带包名编译（不能像 Platforms 那样剥 package 行）；
# Net 只用到 android.util.Base64（不参与本测试），运行期把 android.jar 也带上免得类校验失败。
AJ=/opt/android-sdk/platforms/android-34/android.jar
rm -rf tcls && mkdir -p tcls
javac -encoding UTF-8 -cp "json.jar:$AJ" -d tcls \
  /root/workspace/bili-android/app/src/app/biliparse/Net.java \
  /root/workspace/bili-android/app/src/app/biliparse/BiliApi.java \
  /root/workspace/bili-android/app/src/app/biliparse/model/*.java
javac -encoding UTF-8 -cp "tcls:json.jar" -d tcls TestNetS.java && java -cp "tcls:json.jar:$AJ" TestNetS

# 失败接口退速（Provider.markFailed 的惩罚值 max(旧值, 15 秒)）
# markFailed 是 private static，用脚本从 Provider.java 抠出来套壳，测的仍是仓库里那份实现
python3 gen-markfailed.py
javac -encoding UTF-8 MarkFailed.java TestProviderSpeed.java && java TestProviderSpeed

# 清晰度选择（BiliApi.pickStream：精确命中 / 缺档回落 / avc 优先 / audio 取最高带宽）
# 复用上面 TestNetS 编出来的 tcls（BiliApi + Net + model）
javac -encoding UTF-8 -cp "tcls:json.jar" -d tcls TestPickStream.java && java -cp "tcls:json.jar:$AJ" TestPickStream

# 文件名清洗（Downloader.safeName：路径字符 / 前导点 / 空值兜底 / 截断）
# 同样是从源码抠实现，改了 Downloader.java 要重新跑 gen 脚本
python3 gen-safename.py
javac -encoding UTF-8 SafeName.java TestSafeName.java && java TestSafeName

# 更新清单的数字签名（ManifestSig：切除 sig 字段 + 验签）
# ManifestSig 不依赖任何 Android API（自带 Base64 解码），所以能纯 JVM 跑
javac -encoding UTF-8 -d tcls /root/workspace/bili-android/app/src/app/biliparse/ManifestSig.java
javac -encoding UTF-8 -cp tcls -d tcls TestSig.java && java -cp tcls TestSig .
#   （TestSig 需要一份真实签过的清单放在 signed.json；可用
#    node /root/workspace/bili-android/sign-manifest.mjs <清单> 生成）

# 真实产出的清单能不能被 App 验签通过（改完构建脚本后跑这个）
javac -encoding UTF-8 -cp tcls -d tcls TestRealManifest.java && java -cp tcls TestRealManifest /sdcard/Download/DSH-Go

# 混合媒体（一条推文里既有视频又有图片）：解析后视频和图片都要留住
# fixture 是从真实接口抓的（api.fxtwitter.com/starcasting9/status/2134235461346574608）
python3 gen-mixedmedia.py
javac -encoding UTF-8 -cp "json.jar:$AJ" -d tcls /root/workspace/bili-android/app/src/app/biliparse/model/*.java
javac -encoding UTF-8 -cp "tcls:json.jar:$AJ" -d tcls MixedMedia.java TestMixedMedia.java
java -cp "tcls:json.jar:$AJ" TestMixedMedia

# 下载任务表（软件内进度的多任务聚合；回归点：一个任务结束后另一个还在跑）
javac -encoding UTF-8 -cp "tcls:json.jar:$AJ" -d tcls \
  /root/workspace/bili-android/app/src/app/biliparse/DownloadTasks.java TestDownloadTasks.java
java -cp "tcls:json.jar:$AJ" TestDownloadTasks

# 下载记录（持久化：每个作品存了几个、累计总数、同标题合并计数）
javac -encoding UTF-8 -cp "tcls:json.jar:$AJ" -d tcls \
  /root/workspace/bili-android/app/src/app/biliparse/DownloadLog.java TestDownloadLog.java
java -cp "tcls:json.jar:$AJ" TestDownloadLog

# 平台跳转映射（首页图标墙点一下跳到对应 App）
javac -encoding UTF-8 Platforms.java TestPlatformJump.java && java TestPlatformJump

# 统一预览页的媒体排布（视频页在最前 + 图片依次；srcUrl 要带）
javac -encoding UTF-8 -cp "tcls:json.jar:$AJ" -d tcls \
  /root/workspace/bili-android/app/src/app/biliparse/PreviewMedia.java TestPreviewMedia.java
java -cp "tcls:json.jar:$AJ" TestPreviewMedia

# 横向分页的翻页判定与阻尼（PagerView 依赖 Android 框架，数学部分抽成了静态方法）
javac -encoding UTF-8 -cp "tcls:json.jar:$AJ" -d tcls \
  /root/workspace/bili-android/app/src/app/biliparse/PagerView.java TestPagerMath.java
java -cp "tcls:json.jar:$AJ" TestPagerMath

# 下载合并的时间戳映射（B站 DASH 的 B 帧让解码顺序 PTS 回退，必须映射成单调时间轴）
# 真机样本：avc1.64001F 前 8 帧解码顺序 PTS = 0,2560,1280,640,1920,7680,5120,3840
python3 gen-monotonicpts.py
javac -encoding UTF-8 MonotonicPts.java TestMergePts.java && java TestMergePts
```

## 说明

- `archive/` 里是早期调试残留（Debug*.java / Test.java），无维护价值。
- json.jar 是本机 JVM 用的 org.json 实现（Android 设备上有系统实现，APK 不带它）。
  ⚠️ 注意：**Android 的 optString 和参考实现的 org.json 行为不一样**（字段是 JSON null 时前者返回字符串 "null"、后者返回默认值），
  所以 Net.s 这类防护必须自己写，测试里断言的也是"我们要的行为"而不是 optString 的行为。
- `Platforms.java`、`MarkFailed.java`、`FmtSpeed.java`、`SafeName.java` 都是生成物（已 gitignore），
  改了 app/src 的源码要按上面的命令重新生成再跑 —— 别把生成物提交进仓库，会和源码漂移。
- 本目录已纳入 bili-android 仓库版本控制；`/root/android/test` 是指向这里的符号链接，
  旧路径的命令照常可用。
- 发布脚本的自测是 `node test-publish-mock.mjs`（在 bili-android 仓库里，mock GitHub API 三场景，
  会检查远端清单有没有带签名 —— 没签名 App 会直接拒绝更新）。
- 清单签名是**双端联动**的：发布端（sign-manifest.mjs）切除 sig 字段的方式必须和
  App 端（ManifestSig.strip）逐字节一致，否则验签必失败。
  改任一边的切除逻辑后，先跑 TestSig 再跑 TestRealManifest。
