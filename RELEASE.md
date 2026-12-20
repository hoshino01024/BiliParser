# 发版与更新推送流程

App 的更新检查读的是一个静态 JSON（更新源），默认指向：

```
https://raw.githubusercontent.com/hoshino01024/BiliParser/main/update.json
```

更新页「更新源」里可以改成任何能直接访问的地址（自己的服务器、图床直链都行）。

## update.json 格式

```json
{
  "versionCode": 13,
  "versionName": "2.6",
  "apkUrl": "https://…/BiliParser.apk",
  "size": 86908,
  "sha256": "…",
  "changelog": "更新说明",
  "force": false
}
```

`size` / `sha256` 用来校验下载的安装包，`versionCode` 用来和已装版本比。
`build.sh` 每次构建都会自动生成这份文件到 `/sdcard/Download/DSH-Go/update.json`。

## 每次发版的三步

1. 改 `CHANGELOG.txt`（写本次更新说明，会进清单和弹窗）。
2. `bash /root/android/build.sh` —— 出 APK + update.json 到 `DSH-Go/`。
3. 把两个文件传上去，二选一：

   **a) 自动发 GitHub Release（推荐，需要 PAT）**

   ```bash
   GITHUB_TOKEN=$(cat /root/.bili-publish-token) REPO=hoshino01024/BiliParser \
     node /root/workspace/bili-android/publish-update.mjs
   ```

   脚本做的事：
   1. 仓库不存在就自动建一个公开仓库（token 有建仓权限时）；
   2. 默认分支不是 `main` 时自动从默认分支拉一个 `main`（App 的默认源写死读 `main`，所以不用重打包）；
   3. 创建/复用 `v<versionName>` Release、上传 APK、把 `update.json` 写回 `main`；
   4. **匿名验证**（不带 token，模拟 App）：读 `raw.githubusercontent.com/<REPO>/main/update.json`，
      比对 versionCode / size / sha256，再下载 `apkUrl` 重新算 sha256；不通过退出码 2。

   可选环境变量：`BRANCH`（默认 main）、`DIR`（APK 目录）、`SKIP_VERIFY=1`、`GITHUB_API`（Enterprise/mock）。
   自测：`node /root/workspace/bili-android/test-publish-mock.mjs`（3 个 mock 场景：正常+重复发、空仓库、master 补 main）。

   token 用细粒度 PAT 即可：只勾这个仓库，权限 **Contents = Read and write**。

   **b) 手动传**

   把 `update.json` 和 APK 传到任意静态地址，改 update.json 的 `apkUrl` 指向 APK，
   然后在 App「更新页 → 更新源」填 update.json 的地址。

## 两种更新方式

- **热更新**：应用内下载到缓存，直接调起系统安装器（不用去文件管理器）。
- **下载安装包**：另存到 `下载/BiliParser/BiliParser-<版本>.apk`，并提示路径，用户自己点开装。

两条路都会校验大小和 sha256；清单里 sha256 为空则只校验大小。

## 注意

- 安装包必须由同一份 keystore 签名，否则覆盖安装会失败（`/root/android/bili.keystore`）。
- 更新源如果是 http，会被强制升级成 https 请求。
- PAT 只用于发版脚本，不写进 App；用完可撤销。
- 清单版本不比本机高时 App 不会弹窗（这才能靠发布验证更新流程，得先发一个更高版本的包）。

## 解析内核热更（2.7.0 起，不用安装）

解析层（`Platforms` / `Provider` 各接口 / `BiliApi` / `KuaishouApi` / `Net`）单独编译成 `core.dex`，
App 启动时检查 `core.json`，版本比内置高就下载、校验、设为只读、`DexClassLoader` 加载，**立即生效，不弹安装器**。
加载失败自动回落到内置解析，不会白屏。

```
# 1) 先构建 APK（壳的 classes 是内核编译的依赖）
bash /root/android/build.sh

# 2) 构建内核（参数是内核版本号，必须大于已装 APK 的内置版本）
bash /root/android/build-core.sh 3
```

产物：`DSH-Go/core-v<N>.dex` + `core.json`，发布脚本会一起提交到仓库根目录并做匿名验证。

> 新增解析类（比如 2.8.0 的 `KuaishouApi`）要同步 `build-core.sh` 的 `for f in ...` 复制列表，
> 否则内核编译不进去，发出去的内核会缺少这个平台。

`core.json` 格式：

```json
{
  "coreVersion": 3,
  "apiLevel": 1,
  "url": "https://raw.githubusercontent.com/<REPO>/main/core-v3.dex",
  "size": 44020,
  "sha256": "…",
  "changelog": "这一版内核改了什么"
}
```

规则：

- `coreVersion` 只有大于 App 内置 `CoreVersion.CORE`（来自 `bili-android/core-version.txt`）才会启用；
  改了解析代码就把 `core-version.txt` 和内核版本号一起加 1。
- `apiLevel` 是壳与内核的接口版本（`CoreApi.API_LEVEL`）；接口改了要提升它，旧内核会被忽略。
- 内核只覆盖解析层；界面、播放器、下载引擎的改动仍然要发 APK。
- 内核文件名带版本号（`core-v3.dex`），避免 raw CDN 缓存拿到旧文件。

