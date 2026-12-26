# BiliParser 项目交接（更新于 2026-12-21 晚）

> 手机端「视频解析」App：多平台聚合解析 + 原生播放器 + 下载。零依赖、无 Gradle、手写 View。
> 旧版长篇历史见 git（bili-android 已建仓，首次提交即 v2.8.7 全量）与 CHANGELOG.txt。

## ✅ 已发版 v3.3.10（2026-12-26 晚）—— 当前最新

> - GitHub Release `v3.3.10` 资产 `BiliParser-v40.apk`（194181 字节，sha256 `a9465c4031b5167b…`），清单回读 v40 带签名；内核 v14 不变。源码已推 main（`b564081` + `b744840`），工作树 clean。
> - **国内源 + GitHub 源双线就绪**：App 默认走 `api.荃运荟.cn/biliparser/`（国内直连），GitHub raw 备用；两处清单/APK sha256 完全一致。
> - 以后发版顺序：`build.sh` → `build-core.sh`（若改解析层）→ `publish-update.mjs`（GitHub）→ `publish-cf.mjs`（Cloudflare Pages 国内源）。

## ⚠️ 历史记录（v3.3.10 发版前，本地构建态）—— 主页按钮只留 B站 + 国内更新源

> - **主页按钮**：`MainActivity.applyParsed` 只在 `Platforms.BILI` 且有 `authorMid` 时显示「进入 UP 主主页」；其他平台不显示。`openAuthorHome` 简化为仅 B站站内跳转。
> - **国内更新源**：`Updater.DEFAULT_SOURCE = https://api.荃运荟.cn/biliparser/update.json`，`DEFAULT_CORE_SOURCE = .../core.json`，`APK_HOSTS` 加 `api.荃运荟.cn` 与 `api.xn--pl1a5b634c.cn`。
> - **Cloudflare Pages**：`api.荃运荟.cn` 是 Pages 项目 `starriver` 的自定义域（账号 `f7753689a0ad96aff2e10bfa1c987cac`）。新增 `publish-cf.mjs`：读 `/root/workspace/.cf-publish-token`（0600，不入库），把 APK/内核/重签清单上传到 `/biliparser/`，保留原站 48 个文件。踩坑：manifest 路径必须带前导 `/`；`check-missing` 返回 `[]` 不可信，直接上传全部资产。
> - **国内源已同步并核对**：4 个文件匿名 200，sha256 全一致（APK `a9465c4031b5167b…`、core-v14 `13d997a19d7803dd…`、update.json v40 带签名、core.json v14 带签名）。
> - 内核仍 v14（未改解析层）；APK v3.3.10/code40。**待发 GitHub Release + 推送源码**。

## ✅ 已发版 v3.3.9（2026-12-26 晚）

> - 发版核对：Release `v3.3.9` 资产 `BiliParser-v39.apk`（194181 字节，sha256 `47c92706194e25f3…`）；线上 update.json v39/3.3.9/带签名一致；内核 core-v14.dex（68668 字节，sha256 `13d997a19d7803dd…`）+ 签名 core.json 上线回读一致。源码已推 main（`4f5c461` 功能 + `88996fb` 清单），工作树 clean，发布脚本一次成功。

## ⚠️ 历史记录（v3.3.9 发版前，本地构建态）—— 进入主页全平台适配

> - `Parsed.authorHomeUrl` + `Provider.firstId/homeUrl`：B站/快手/抖音/小红书/微博/X/TikTok 七平台尽力提取作者 ID 拼主页 URL（实测微博 `author.id`、TikTok `author.unique_id` 有效）。
> - `MainActivity.openAuthorHome`：B站/快手走 App 内 ProfileActivity；其余平台或没 mid 时用 `ACTION_VIEW` 打开 URL（系统交给对应 App 或浏览器）。
> - 内核升 v14（core-v14.dex 68668 字节 sha256 `13d997a19d7803dd…`）；测试新增 TestAuthorHome 14 断言，全套 10 组全绿。
> - APK v3.3.9/code39 sha256 `47c92706194e25f3…`，待发版。

## ✅ 已发版 v3.3.8（2026-12-26 晚）

> - 发版核对：Release `v3.3.8` 资产 `BiliParser-v38.apk`（190085 字节，sha256 `e7d4882918aeda76…`）；线上 update.json v38/3.3.8/带签名一致；内核 core-v13.dex（66784 字节，sha256 `51318765149110ac…`）+ 签名 core.json 上线回读 v13 一致。源码已推 main（`b7db8c4` 修复 + `6400bac` 内核版本 + `4c993aa` 清单），工作树 clean，发布脚本一次成功。

## ⚠️ 历史记录（v3.3.8 发版前，本地构建态）—— 修复视频误判主页 + 主页入口按钮

> - **P0 修复**：`BiliSpaceApi.resolveMid` 原来在拿到非 space 的 200 页面后还会读 HTML body 搜 `/space/<mid>`；B站视频页 HTML 必带 UP 主主页链接，导致 **b23.tv 视频短链全被误判成 UP 主主页**。改为只认「最终跳转 URL 的路径」，视频页直接抛异常让 `startParse` 落回 `Engine.parseAuto`。
> - **新功能**：单视频结果卡下方新增「进入 UP 主主页 / 进入作者主页」按钮（`authorHomeBtn`）。`Parsed` 新增 `authorMid`（B站 `owner.mid`、快手 `userEid`）；`ProfileActivity` 新增 `EXTRA_MID`，按 mid 直接拉主页。
> - **内核升 v13**：改了 Provider/KuaishouApi/Parsed，core-v13.dex 66784 字节 sha256 `51318765149110ac…`。
> - 测试 9 组全绿（TestBiliSpace 194 断言）；APK v3.3.8/code38 sha256 `e7d4882918aeda76…`，待发版。

## ✅ 已发版 v3.3.7（2026-12-26 晚）

> - 发版核对：Release `v3.3.7` 资产 `BiliParser-v37.apk`（190085 字节，sha256 `ba2257f907c53e3f…`）；线上 update.json v37/3.3.7/带签名/sha256 一致；内核 v12 不变（core.json 回读一致）。源码已推 main（commit `7a5bf85` 功能 + `7590c9c` 发布 + `0434c13` 清单），工作树 clean；`publish-update.mjs` 一次成功。

## ⚠️ 历史记录（v3.3.7 发版前，本地构建态）—— B站主页 + UI + 历史统一

> - **B站个人主页解析**（新类 `BiliSpaceApi.java`，纯本地不进内核）：
>   - 分享链 `https://b23.tv/ljHPqFe` → 302 到 `m.bilibili.com/space/<mid>`，抠 mid=3493273484135157。
>   - 作者资料 `x/web-interface/card`（昵称/头像/签名/粉丝/关注）；作品列表 `x/space/arc/search?mid=&ps=30&pn=&order=pubdate`，**必须 App UA + Referer `https://m.bilibili.com/`**（web UA 会 412，WBI 签名也救不了）；每页 30 条，支持分页加载更多；vlist 带 play/comment/video_review/length/bvid/title/pic/author。
>   - 点开作品：`Engine.parseAuto` 拿完整 DASH/清晰度 → `MainActivity.pendingParsed` → 回到主界面结果卡。
> - **历史记录结构性修复**：所有成功分支统一走 `MainActivity.recordHistory()`（在 `startParse` 后台线程），删除 `applyParsed` 与 `openProfile` 里分散的写入；主页点开的 B站视频也补记历史。以后新增解析分支只要调 recordHistory 就不会漏。
> - **UI 优化**：结果卡统计改独立胶囊行 `fillStatsChips`；ProfileActivity 统一支持快手/B站，作者资料卡 + 统计胶囊 + 圆角网格；首页加副标题与输入框提示。
> - **内核仍 v12**（本轮未改 Provider/BiliApi/KuaishouApi/Platforms/Net，无需重建内核）。
> - 测试：新增 `test/TestBiliSpace.java`（192 断言，含真实 vlist fixture），全套 9 组全绿。
> - APK：v3.3.7/code37，sha256 `ba2257f907c53e3f…`；**待发版**。

## ✅ 已发版 v3.3.6（2026-12-21 晚）

> - **发版核对**：Release `v3.3.6` 资产 `BiliParser-v36.apk`（185989 字节，sha256 `a43b6c688aba86cc…`）；线上 update.json v36/3.3.6/带签名/sha256 一致；内核 core-v12.dex（66696 字节，sha256 `8ec609aea98e3894…`）+ 签名 core.json 线上回读 v12 一致。源码已推 main（commit `1bb3e4d` 功能 + `831f813` 发布 + `7fcb933`/`ec27ab7` 内核），工作树 clean。
> - 本次 `publish-update.mjs` 一次成功（无上次的 422 误判）。8 组离线单测全绿（含 TestStats 22 断言）。

## ⚠️ 历史记录（v3.3.6 发版前，本地构建态）—— 单视频统计

> - **新功能**：单视频解析结果参数行显示播放▶/点赞♥/收藏☆/评论💬/分享↗/投币◉/弹幕（有就显示、万/亿缩写）。
> - **适配**：B站官方(stat 全字段)、BugPk 全系(多候选字段名容错)、快手本地(单作品页)、X(favorite=赞/bookmark=藏/views.count=播)、Tikwm(play/digg/collect)、微博(numbers)。第三方接口字段拿不到就显示 0，不影响主解析。
> - **内核升 v12**：这次改了解析层（Provider/KuaishouApi/Parsed），**必须重建内核**（不像主页功能只走壳）。core-v12.dex 66696 字节 sha256 `8ec609aea98e3894…`，内置内核也同步 v12（build.sh 读 core-version.txt=12）。
> - 改动文件：Provider.java（fillStats/fillXStats/numAny/pick + 各 Provider 调用）、KuaishouApi.java（build 填统计）、Parsed.java（新增 3 字段）、MainActivity.java（fmtCount + facts 行）、AndroidManifest.xml、core-version.txt、test/TestStats.java（22 断言）。
> - APK：v3.3.6/code36，内置内核 v12；测试 8 组全绿（TestStats 22 断言）。
> - **待发版**：`publish-update.mjs` + 推送。注意脚本会因网络抖动把「创建 Release 422」误判失败（见下方 v3.3.5 踩坑），重跑一次即可。

## ✅ 已发版 v3.3.5（2026-12-21 晚）

> - **发版状态**：GitHub Release `v3.3.5` 资产 `BiliParser-v35.apk`（185989 字节，sha256 `23c6ec4dc2e0dc79…`），`update.json` 匿名回读 v35/3.3.5/带签名/sha256 一致；内核 `core-v11.dex`（59584 字节，sha256 `2c034454c5307407…`）+ 签名 `core.json` 已上线（contents API 回读 v11 一致）。
> - 源码已推送 main（commit `ae9df88` 功能 + `0b35814` 发布 + `0823c3b`/`8877b6f` 内核清单），工作树 clean。
> - 发布踩坑：第一次跑 `publish-update.mjs` 时网络抖动，`fetch failed` 触发重试，第二次创建 Release 返回 422（tag 已存在）脚本误判退出；但 Release 其实已建好、无资产。重跑一次走「复用 Release」分支，全流程成功。**教训**：创建 Release 的 422 若因 tag 已存在应视为成功，下次网络差时可先查 Release 再决定。
> - jsDelivr 缓存的 core.json 还是 v10（约 5 分钟缓存），contents API / raw 是 v11，App 用 raw 源不受影响。

## ⚠️ 历史版本记录（v3.3.5 发版前，本地构建态）

> v3.3.5 在 v3.3.4 基础上按用户第二轮真机反馈补：
> 1. **主页入历史**：`openProfile` 里把主页链接记入 History（和单作品一样 url 去重、12 条上限），点历史条目走 `startParse` → 自动探测主页 → 跳回主页页。
> 2. **视频角标**：主页 feed 里视频作品 `mainMvUrls` 常为空，改用 `photoType` 判别（含 VIDEO → 视频）；`Parsed` 新增 `photoType`。点开重解析拿到真实类型后**回填角标**（`adapter.notifyDataSetChanged`），即使粗判错也能矫正。
> 3. **统计显示**：主页头部加粉丝/获赞/关注（`ownerCount.fan/like/follow`）+ 作品总数（`ownerCount.photo`，实测该号 420 个作品但分享页只给 15 条）；网格每格底部显示播放/点赞（`viewCount/likeCount`）。`Parsed` 新增 `viewCount/likeCount/commentCount/forwardCount`，`ProfileResult` 新增 `fans/totalLikes/following/workCount`。
> - **关键实测**：`ownerCount` = {fan:314033, photo:420, follow:26, like:0, collect:0}；feed 统计 = viewCount/likeCount/commentCount/forwardCount；图集号 photoType 全是 SINGLE_PICTURE（视频号应为 VIDEO 类，未抓到样本验证，靠重解析回填兜底）。
> - APK：v3.3.5/code35，sha256 `23c6ec4dc2e0dc79…`，签名不变可覆盖装；`update.json` 本地已生成未发布。测试 7 组全绿（TestProfileParse **211 断言**）。
> - **✅ 真实视频号验证（用户给的 `v.kuaishou.com/KNNVSrkx` = jojo玩转龙虾主页）**：15 条全 `photoType=VIDEO`、`mainMvUrls` 全空 —— 正是「视频被判成图集」的根因。v3.3.5 的 `photoType` 判别把 15/15 全判成视频，测试通过（fixture 存入 `test/fixture-video-profile.json`）。该号 ownerCount={fan:1553, photo:44, follow:1}，feed 统计 view/like 齐全。
> - 两个真实 fixture 已入库：`test/fixture-album-profile.json`（羊村懒大王，图集号）、`test/fixture-video-profile.json`（jojo玩转龙虾，视频号）。
> - **待真机验证**：主页入历史、头部统计行、作品播放/点赞角标、视频角标现在应直接显示「视频」（photoType 判别，无需点开）。

## ⚠️ 本地未发布版本（v3.3.4 / code 34，历史）

> 这是**刚在本地构建、尚未发版/推送**的版本，别和下面已发布的 v3.3.2 混淆。
> - **新功能**：快手**主页分享链本地批量解析** —— `v.kuaishou.com/xxx` 分享链接（落点 `/fw/user/<id>`）的 INIT_STATE 里内嵌 `feeds` 作品列表（键名被混淆，按结构递归找）。纯本地解析，不依赖第三方接口。
> - **v3.3.4 三处修复（用户真机反馈）**：
>   1. **视频被当成图集**：主页 feed 字段不全，视频/图集判断不准。改为**点开作品时用 photoId 重新解析单作品页**（`KuaishouApi.parse` + `workUrl`，已实测 `c.kuaishou.com/fw/photo/<photoId>` 能拿到完整字段），拿准确的类型/地址再进预览页；`Parsed` 新增 `photoId` 字段。
>   2. **主页展示**：`ProfileActivity` 加作者资料头部（头像 `headurls`、昵称 `user_name`、简介 `user_text`、作品数），`fillAuthor` 用 feeds 里的 `userEid`/`userId` 匹配主人，避免把「推荐用户」当主页主人。
>   3. **加载更多**：实测 graphql 分页要 captcha（`result=400002`），本地拿不到；`更多`按钮改为明确提示「只公开最近作品，更多需登录，可浏览器打开」。主页分享链首屏 15 条、`pcursor=no_more`（这个号确实只有 15 条，不是分页截断）。
> - 改动文件：`KuaishouApi.java`（`parseProfile`/`ProfileResult`/`findFeeds`/`fromFeed`/`fillAuthor`/`workUrl`）、`ProfileActivity.java`（主页页：头部+网格+点开重解析）、`PreviewMedia.java`（`fromParsed`）、`Parsed.java`（`photoId`）、`MainActivity.java`（快手链接先探测主页）、`AndroidManifest.xml`、`test/TestProfileParse.java`（真实 fixture，97 断言）。
> - **关键实测**：主页分享链本地拉作品；`www.kuaishou.com/profile/<id>` 跳首页无数据；`c.kuaishou.com/fw/photo/<photoId>` 能重解析单作品；BugPk 无主页接口。抖音主页仍要 a_bogus，未做。
> - **本地解析默认优先**：快手本地解析在 `Provider.orderCandidates` 早已强制排第一（人工指定模式除外）；本次没改这条，只新增主页分支。
> - **内核没动**（仍 v11）：新功能走壳里的 `KuaishouApi.parseProfile`，不经热更内核，所以无需重建 core.dex。
> - APK：`/sdcard/Download/DSH-Go/BiliParser.apk` v3.3.4/code34，sha256 `a013f564b1ede0be…`，签名不变可覆盖装；`update.json` 本地已生成但**未发布到 GitHub**。
> - 测试：7 组离线单测全绿（含新 `TestProfileParse` 97 断言）。
> - **待用户真机验证**：装 v3.3.4 → 解析 `https://v.kuaishou.com/KSuR3nJa` → 应看到作者头部（羊村懒大王/简介/作品数）+ 15 个作品网格 → 点视频作品应正确按视频播放（不再误判图集）。确认后再决定是否发版+推送。

## 一句话现状（已发布 v3.3.2）

- **APK**：`/sdcard/Download/DSH-Go/BiliParser.apk`，**v3.3.2 / versionCode 32**，内置内核 v11，约 174KB。签名不变，覆盖安装。**含 v3.0.0 ~ v3.3.2 全部改动。**
- **✅ 发版状态（2026-12-21 晚）**：v3.3.2 **已发版并核对线上** —— GitHub Release `v3.3.2` 资产 `BiliParser-v32.apk`（177797 字节，sha256 `cc5cc73ea779768f…`），`update.json` 匿名回读 v32/3.3.2/带签名；热更内核 `core-v11.dex`（59584 字节，sha256 `2c034454c5307407…`）+ 签名 `core.json` 已上线回读通过。本地源码已推送 main 并合并远端发布提交。
- **⚠️ 待办**：**真机验证仍未完整做** —— 手机操控开关在 dsh-go 设置里处于关闭状态。用户自测反馈：B站 DASH 下载播放卡顿（已尝试两种修法并做成可选下载模式），以及首页底部那坨无样式下载记录（已删，统一走记录页）。这些改动发版了但**没确认最终效果**，下次会话优先问用户：新版本里两个下载模式是否流畅、首页是否干净。
- **统一预览页**：图片和视频在同一个列表里左右滑动看完（`MediaPreviewActivity` + 手写 `PagerView`）。
  混合媒体的主按钮是「预览全部」，纯图集是「预览 N 张图」。
- **热更内核**：`core-v11.dex`（59KB）+ 已签名的 `core.json` 已发布（线上校验通过）。v3.3.2 又改了 `BiliApi`（新增 `getPlayUrlProgressive`），内核已同步重建到 v11。**注意：内核带一份 Provider/BiliApi 副本会覆盖壳里的解析层实现 —— 改解析层必须同时重建内核（`build-core.sh`）并提 core-version.txt，否则修复不生效。**
- **源码**：`/root/workspace/bili-android`（main 分支，工作树 clean）；网页版 `/root/workspace/bili-parser`（已推送，2 个提交上线）。
- **入库范围**：源码 + `tools/`（build.sh 等构建脚本）+ `test/`（离线单测）+ 本文档都在仓库里；
  `/root/android/` 下的对应文件是**符号链接**指向仓库（旧路径命令照常可用）。
  密钥与口令（`.keystore` / `.keystore-pass` / `release-signing.key`）留在 /root/android 且已 gitignore，**绝不入库**。
- **历史记录**：`/sdcard/Download/DSH-Go/HANDOFF.md` 是 v2.8.1 时期的历史交接稿（含快手动图调研等细节），与本文不是同一份，别搞混。
- **状态**：八轮审计覆盖全部 28 个源文件（29 减去已删的 DouyinApi）。离线单测 16 组约 315 断言全绿（含新增时间戳映射 16 断言）。**B站 播放卡顿的最终效果没真机确认**——用户说「算了就这样吧」，两个下载模式发版了但没复测，下次会话务必先问。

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
