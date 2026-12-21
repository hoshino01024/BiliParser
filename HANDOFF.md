# BiliParser 项目交接（更新于 2026-12-21）

> 手机端「视频解析」App：多平台聚合解析 + 原生播放器 + 下载。零依赖、无 Gradle、手写 View。
> 旧版长篇历史见 git（bili-android 已建仓，首次提交即 v2.8.7 全量）与 CHANGELOG.txt。

## 一句话现状

- **APK**：`/sdcard/Download/DSH-Go/BiliParser.apk`，**v3.3.1 / versionCode 31**，内置内核 v10，约 170KB。签名不变，覆盖安装。**含 v3.0.0 ~ v3.3.1 + 四路审查补丁（commit `3b0c79b` / 原 `2b253a5`）。**
- **✅ 发版状态（2026-12-21）**：v3.3.1 **已发版并核对线上** —— GitHub Release `v3.3.1` 资产 `BiliParser-v31.apk`（173701 字节，sha256 `64975e16a9390228…`），`update.json` 匿名回读 v31/3.3.1/带签名；热更内核 `core-v10.dex`（59136 字节，sha256 `0d75eda383ac1e2a…`）+ 签名 `core.json` 已上线回读通过。本地源码提交已 rebase 远端发布提交后推送 main（远端另有 3 个发布脚本自动提交：release/core dex/core manifest）。发布脚本自测 3 场景全过。
- **⚠️ 待办**：**真机验证还没做** —— 手机操控开关在 dsh-go 设置里处于关闭状态，无法在本会话里安装 APK 并跑关键场景。用户需在「设置 → 手机操控」打开并重启引擎后再验证；或用户自己装包验证。重点场景见下方「遗留事项 1」。
- **统一预览页**：图片和视频在同一个列表里左右滑动看完（`MediaPreviewActivity` + 手写 `PagerView`）。
  混合媒体的主按钮是「预览全部」，纯图集是「预览 N 张图」。
- **热更内核**：`core-v10.dex`（58KB）+ 已签名的 `core.json` 已发布（线上校验通过；内核 dex 含 `parseFxMedia`/`pickVideo` 混合媒体修复 + 本轮 Provider 竞速惩罚修复）。**注意：内核带一份 Provider 副本会覆盖壳里的解析层实现 —— 改解析层必须同时重建内核（`build-core.sh`）并提 core-version.txt，否则修复不生效。**
- **源码**：`/root/workspace/bili-android`（main 分支，工作树 clean）；网页版 `/root/workspace/bili-parser`（已推送，2 个提交上线）。
- **入库范围**：源码 + `tools/`（build.sh 等构建脚本）+ `test/`（离线单测）+ 本文档都在仓库里；
  `/root/android/` 下的对应文件是**符号链接**指向仓库（旧路径命令照常可用）。
  密钥与口令（`.keystore` / `.keystore-pass` / `release-signing.key`）留在 /root/android 且已 gitignore，**绝不入库**。
- **历史记录**：`/sdcard/Download/DSH-Go/HANDOFF.md` 是 v2.8.1 时期的历史交接稿（含快手动图调研等细节），与本文不是同一份，别搞混。
- **状态**：八轮审计覆盖全部 28 个源文件（29 减去已删的 DouyinApi）。第 6 轮「性能/内存/线程」11 条、安全审计的更新链签名漏洞、构建/发布链审计的可复现性与回滚问题、第八轮四路审查 30+ 问题均已修复并重建产物；离线单测 16 组约 299 断言全绿。**代码侧已到头，仍未跑过真机**，等用户装一遍验证。

## 环境（Android 手机上的 proot Ubuntu 24.04）

- 无沙箱后端：跑命令直接申请 `danger-full-access`（workspace-write 必被拒）。
- 无 adb / curl：探测用 `node` / `python3`；真机验证只能靠用户装 APK。
- 手机存储在 `/sdcard`，产出统一放 `/sdcard/Download/DSH-Go/`。
- SDK 在 `/opt/android-sdk`（build-tools 只有 x86_64 二进制，aapt2/zipalign 走 qemu 转译）。

## 常用命令

```bash
bash /root/android/build.sh          # 壳 APK + update.json（自动签名清单；版本号自动读 manifest）
bash /root/android/build-core.sh 8   # 内核 core.dex + core.json（自动签名；API_LEVEL 自动读 CoreApi.java）
node test-publish-mock.mjs           # 发布脚本自测（在 bili-android 目录，3 场景，含签名/回滚检查）
# 离线单测跑法见 test/README.md（/root/android/test 是指向它的符号链接）
```

- 构建脚本本体在仓库 `tools/`（`/root/android/*.sh` 是符号链接）——**改脚本直接改仓库里的**。
- 构建链护栏（都已生效，别绕过）：zip 带 `-X`+固定 mtime 保证 APK 可复现；keystore 缺失直接报错
  （绝不静默重建）；签名口令走 `env:` 不走 argv；源码用了 java.time/nio.file 会构建失败（API 24 没有）；
  build-core.sh 校验壳 classes 比源码新（否则 static final 常量内联旧值，内核被静默拒绝）。

- 签名：`/root/android/bili.keystore`，口令在 `/root/android/.keystore-pass`（0600）。
- **GitHub token**：`/root/workspace/.bili-publish-token`（0600，classic `repo` scope；
  同一份也放在 `/root/.bili-publish-token` 供旧脚本用）。
  其他会话要发版/推仓库，直接读这个文件即可，不要再问用户要 token。
  用法：`TOKEN=$(cat /root/workspace/.bili-publish-token)`；
  git 推送用 `git -c credential.helper= -c http.extraHeader="Authorization: Basic $(printf 'x-access-token:%s' "$TOKEN" | base64 -w0)" push origin main`
  （注意：**不能**用 `Authorization: Bearer` 推 git，GitHub 会报 403）。
- **发布清单签名**：`/root/android/release-signing.key`（0600，私钥，**不进仓库**）；
  公钥内置在 `ManifestSig.java` 的 `PUBKEY_B64`。build.sh / build-core.sh 生成清单后自动签名，
  缺私钥会跳过签名并提示（此时 App 会拒绝该清单，别发布）。
  换密钥：`bash /root/android/gen-signing-key.sh` → 把新公钥写进 ManifestSig.java → 重发所有清单。
- 发版：改 manifest 版本（两处 build.sh 自动跟随）→ build.sh → 若改解析层则 build-core.sh 升版本 → publish-update.mjs（需 PAT）。
  ⚠️ 清单必须带签名，App 端会验签；publish-update.mjs 已自动签名，mock 自测会检查这一点。

## 架构速查

```
壳 classes.dex：Activity×5 + Downloader + DownloadService + Updater + Ui/ProgressStrip + 内置解析层(回退)
内核 core.dex ：app.biliparse.core.CoreImpl + 复制改包的 Provider/BiliApi/KuaishouApi/Platforms/Net
                → build-core.sh 复制列表里删/加类要同步，否则内核缺类
数据模型      ：model/{Parsed,Quality,Stream,ProviderInfo} 壳内核共享
Engine        ：统一入口，热更内核优先、异常回落内置；hot 字段 volatile
```

- 接口清单 13 个（2026-12 实测可用）：B站官方/BugPk 全家/星之阁/快手本地/TwitterSyn/vx/fx/fixvx/tikwm。清单与坑详见 `Provider.java` 类注释。
- 平台识别顺序与坑（X 19 位 id 歧义、t.cn 边界等）见 `Platforms.java` 注释。

## 关键调研结论（别再踩一遍）

- 抖音纯 HTTP 需要 `uifid + a_bogus` 签名（VM+SM3+RC4），分享页 `_ROUTER_DATA` 已无数据 → 只能靠第三方接口（bugpk 免 key 可用）。
- 快手 H5 `window.INIT_STATE` 可本地解析（图集/单图+音乐/视频），graphql 有 captcha。
- vxTwitter/fixvx 必须用 bot UA（浏览器 UA 被 Cloudflare 403）；微博要解 base64 代理链 + `Referer: weibo.com`。
- BugPk 的 `code` 在 body、HTTP 恒 200；Android `optString` 遇 JSON null 返回 "null" 字符串。
- raw.githubusercontent.com 约 5 分钟缓存：内核文件名带版本号规避。
- 抖音/微博直链几小时过期，必须现取现用。

## 七轮工作摘要（2026-12-20）

1. **审计轮 1**（四并行子代理）：UI 骨架屏错位+动画泄漏、下载临时文件污染/句柄泄漏、解析 NPE/溢出、构建链版本降级风险等 40+ 项，高/中价值全落地。
2. **审计轮 2**：正则缓存、三处 Activity 生命周期泄漏、POST_NOTIFICATIONS 运行时申请、发布链重试/脱敏。
3. **UI 大改**（用户六方案全选）：首页空态+解析历史、沉浸式结果卡、长按封面操作面板、5 套主题色+封面取色、动效。
4. **盲区审计**（播放器/服务）：通知缺渠道必现丢失、retryPlain 中途冻结、缓冲纠偏回拉等修复；死代码清理（删 DouyinApi 整类等，内核 53K→50K）。
5. **工程整理**：saveToTree 空文档残留修复、copy() 句柄泄漏修复、bili-android git init、网页版改动提交、测试脚本归档+README。
6. **第 6 轮**（性能/内存/线程专项，通读 28 个源文件）：确凿 11 条全修——封面 LRU 没按字节计上限（竖封面 8MB/张永不淘汰）、图集缩略图按原图原尺寸解码（单张 36MB）、滚动积压几十个整图下载、首页单线程池把取流堵住 20 秒、解析无预算无取消、Surface 不 release、下载通知 80ms 一次、进度条每 250ms 新建动画器。解析层另修 optString 的 JSON null 污染（23 处）、5xx 重试、接口并发竞速 + 45 秒预算、失败接口惩罚下沉。同期证伪 8 条被点名的假设（历史记录实际限 12 条、正则已预编译、网格已复用 convertView、主线程无网络请求、下载是流式写盘等），见 `/root/workspace/audit/perf.md`。
7. **第 6 轮安全审计**（`/root/workspace/audit/security.md`）：没找到能被外部 App 直接利用的提权漏洞（ApkProvider 路径穿越已挡、无 WebView、零日志、无过时存储权限）。真正的洞在更新链：**清单里的 sha256 和文件同源**，攻破更新源即可同时替换两者，而内核是动态执行的代码 → 等于远程代码执行后门。已改为清单数字签名（私钥只在发布机，App 内置公钥验签）+ 下载域名白名单 + 安装包 sha256 必填 + 关闭 allowBackup（解析历史含私密链接，原本会进云备份）。
8. **第 7 轮构建/发布链审计**（`/root/workspace/audit/build-test.md`）：修了 4 个真问题——APK 字节不可复现（zip 缺 `-X`，mtime/UID 进了哈希，两次构建不同 sha256）；发布链无回滚（先删资产→切指针→才验证，中途失败留下 404 清单）；keystore 缺失被静默重建（老用户全体装不上且零提示）；签名口令进 argv（/proc 可见）。另加两条护栏（java.time 是 API 26+ 的、壳 classes 过期会内联旧常量）。产品侧顺手修 pickStream 静默降档与 safeName 隐藏文件。测试与构建脚本从此入仓库（`test/`、`tools/`，/root/android 留符号链接），离线单测 10 组 128 断言。

## 遗留事项

0. **v3.1.0 的三个问题当时没真修好**（用户反馈"所有问题都没有成功修复"）。根因与教训：
   - 混合媒体丢图的真凶是 `Twitter` provider 的 **fx 分支**（`api.fxtwitter.com`），不是 `TwitterSyn`。
     fx 把图片收进临时 list 后，**只在「没有视频」时才赋给 `p.images`**，有视频就整段丢弃。
     修法：抽出 `Provider.parseFxMedia()` 静态方法，图片视频都保留，`p.mixed=true`。
   - **内核覆盖壳的修复**：core.dex 里带着 Provider 的副本，`Engine` 优先用内核。
     改解析层只改壳 → 用户看到的是内核的旧逻辑。必须同时 `build-core.sh` 重建内核 + 提 `core-version.txt`。
     （v3.1.0 时内置 v8 / 线上内核 v8，`version <= CoreVersion.CORE` 恰好让内核被拒，才让壳的改动侥幸生效 —— 但这是巧合，不能依赖。）
   - 下载进度条闪一下就没：进度标志在工作线程才置位，主线程轮询有竞态；多任务时先结束的那个把标志置 false。
     修法：`DownloadTasks` 任务表 + 聚合，全部结束才收进度。
   - **教训**：改解析层后必须问"内核那份副本同步了吗"；修 bug 要先抓真实 API 响应确认字段结构，别凭印象改。
   - v3.2.0 又补了一轮独立代码审查（子代理），抓出 12 个真 bug 并全修，其中几个是**新引入的**：
     `startForeground` 在工作线程调（可能超系统 5 秒期限被杀进程）、完成通知复用前台通知 ID（服务一停就被收走）、
     `totalSaved()` 用进程累计数（第二轮失败会显示成上一轮的成功）、记录区跟着进度条一起被藏、
     混合媒体图片先完成就发「下载完成」通知、宽限期一过轮询就永久死掉。
     **教训**：涉及「多个任务 + 通知 + 生命周期」的逻辑，静态推理不够，要专门审一轮。
   - v3.3.0 的统一预览页又审了一轮，抓出 9 个真 bug 并全修：旋转后页码与显示的页对不上、
     双指缩放后分页卡在半页（ACTION_POINTER_DOWN 置的 scaling 一直没复位）、
     先横拖再转纵拖时页面卡在两页之间、DASH 视频存成无声（自己解析直链，应该传 bvid 让服务合并音视频）、
     丢了 srcUrl 导致抖音/微博/X 的过期直链下不了、封面重复下载解码、
     每页常驻全尺寸图（10 张约 60MB，低配机 OOM）、连点「全部保存」重复入队。
     **教训**：手势 + 多页 + 异步加载的组合，手写框架最容易出错 —— 手势状态机尤其要单独审。
   - **发布踩坑**：网络抖动时 `publish-update.mjs` 的「切指针前验资产」那步会失败 → 线上停在旧版
     （安全，但用户收不到更新）。补了 `finish-publish.mjs`：APK 已上传且人工核对过 sha256 时用它切指针，
     脚本自带安全闸（切之前仍会重新下载远端资产核对 sha256）+ 回读失败自动回滚。
   - **v3.3.0 补丁（commit 2b253a5）**：四路子代理并行审查（UI交互/下载通知/解析更新/资源生命周期）
     又抓出 30+ 真问题并全修，其中 P0 是「B站 DASH 下载从未成功过」（DownloadService 自己那份 pickStream
     只收 .mp4，DASH 直链是 .m4s；改成复用 Engine.pickStream）。
     **教训**：同一份逻辑（播放取流 vs 下载取流）千万不要写两份 —— 一份修了另一份没修，
     DASH 下载就是这么坏的。另外「失败/部分成功/成功」三态判断要贯穿服务、通知、UI 三层。

1. **真机验证**（最重要）：UI 大改 + v3.2.0 新改动全是静态代码没跑过。
   **v3.2.0 重点验证**：
   - 混合媒体（https://x.com/starcasting9/status/2134235461346574608）应同时出现「播放视频」和「查看图集」两个按钮，图片数应为 1
   - 点「下载」后软件内进度条应持续显示直到 100%，**不是闪一下就没**；下完后应显示「下载完成 · 已保存 N 个」且**不清空**
   - 解析下一条后，「下载记录」区应仍然可见（不随进度条一起消失）
   - 下载失败时界面应显示「下载失败 + 原因」，**不能显示成「下载完成」**
   - 桌面长按图标 → 应出现「解析B站/解析抖音/解析小红书/解析X/下载记录」快捷方式
   - 在别的 App 里长按选中带链接的文字 → 浮动菜单应出现「视频解析」（若仍需展开，用桌面快捷方式）
   - 首页底部应有独立的「检查更新」按钮和当前版本号
   **v3.3.0 重点验证（统一预览页）**：
   - 混合媒体那条推文（starcasting9/status/2134235461346574608）的主按钮应是「预览全部」
   - 预览页第 1 页是视频（显示封面 + 播放按钮），第 2 页是那张图；左右滑动要能连续跟手
   - 图片页双指缩放 / 双击放大要正常；**缩放之后分页不能卡住**（审查修过这个 bug）
   - 旋转屏幕后页码和显示的页要对得上
    - 预览页「全部保存」：B 站视频要**有声音**（走 bvid 分支合并音视频），图片也要一起存
    **v3.3.1 重点验证（四路审查补丁，必测）**：
    - 装包覆盖安装后，App 内「检查更新」显示已是最新版本（v3.3.1），内核自动升到 v10
    - **B站 DASH 视频下载**：下完的文件**有声音**（这是 P0，此前从未成功过）
    - 粘贴一个无效链接 / 断网解析 → 提示应是普通解析失败，**不能出现「内核异常」**，且热更内核仍可用（下一条正常链接能解析）
    - 下载过程：进度条持续到 100%，失败显示失败原因、部分成功显示「部分完成」，不能显示成完全成功
    - 播放时来电 / 切出去：视频应暂停；拔耳机应暂停；重试播放后倍速设置保留
    - 多任务并发下载：下载记录条数不互相覆盖，跨轮下载归属正确
    - 首次下载应已申请通知权限，通知能正常显示进度与完成
 2. **已发布**：v3.0.0（APK + 签名清单 + 内核 v8）、v3.3.1（APK + 签名清单 + 内核 v10，2026-12-21）与网页版均已上线；v3.3.1 线上清单已匿名回读核对，但**真机尚未验证**。raw 的 CDN 缓存约 5 分钟，改完清单后别急着看 raw，等一会儿或用 contents API 查。清单签名机制是新的 —— publish-update.mjs 自动签，App 端会验签，签名对不上会直接拒绝更新。
3. **第 6 轮遗留**：动图模式每 1.5 秒仍会下一次图（建议改用缓存缩略图）；图集大图翻页不回收旧 Bitmap（靠 GC/LRU）；`Engine.attach()` 的 DexClassLoader 仍在主线程（启动白屏几十到几百毫秒）。
4. **24/7 分享链接**：要国内 IP 机器（GitHub 静态页跨域不通、CF Worker 跑不了 ffmpeg 且违反 ToS）。
5. 网页版仍只支持 B 站（APK 端早已多平台）；`.cache` 113MB 可清。
6. **待决策**：上不上 Google Play。当前形态（自更新 APK + REQUEST_INSTALL_PACKAGES + 动态加载 dex）与 Play 政策冲突，上架需改用 In-App Update 并砍掉热更内核；且 2026 年 Play 的 target API 门槛已高于 34，升级 targetSdk 要一并处理 edge-to-edge（现在用的 setStatusBarColor 在 targetSdk 35+ 下失效）。
7. **第 7 轮遗留（可选优化，别在真机验证前动）**：APK 还能压 8~12KB——v1 签名 minSdk=24 用不上（约 4.3KB，`--v1-signing-enabled false`）、javac 加 `-g:none` 去行号（约 12.6KB，**但会牺牲崩溃堆栈行号，真机验证期不建议**）、zip 上 `-9`；`-nowarn` 还压着 31 条编译警告（12 条 deprecation 要改代码：onBackPressed/setSystemUiVisibility 等，等 targetSdk 升级时一并清）。
