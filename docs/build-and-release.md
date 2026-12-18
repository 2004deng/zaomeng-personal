# 构建与发布

本文约定造梦 Android APK 的本地构建、GitHub Actions 发布和签名规则。目标是：
**同一个版本号下，本地包与 CI 包使用同一证书，可以互相覆盖安装。**

## 1. 固定身份

| 项 | 值 |
| --- | --- |
| applicationId | `com.deng2004.zaomeng` |
| `minSdk` / `targetSdk` / `compileSdk` | 24 / 36 / 37 |
| 签名证书 SHA-256 | `f36ce6b8f2b8df4a5eed38c3cc1d78f420c266d2f5d10729f2cde137ad5608dc` |

覆盖安装需要同时满足：

1. applicationId 相同；
2. 签名证书相同；
3. 新包 `versionCode` 不低于已安装版本。

换 applicationId 或换证书等于换一个应用，旧数据不会跟随。

## 2. 本地构建

需要 JDK 21 和 Android SDK。签名文件放在 `kmp/`：

- `kmp/personal-release.jks`
- `kmp/keystore.properties`

两者都被 gitignore，**不得提交**。配置好后：

```bash
cd kmp
./gradlew :app:androidApp:assembleDebug
./gradlew :app:androidApp:assembleRelease
```

当前 Gradle 配置会：

- release 使用 `personal-release.jks` 签名；
- debug 也使用同一 keystore 签名；
- debug 与 release 使用同一个 applicationId，不再有 `.test` 后缀。

产物：

```text
kmp/app/androidApp/build/outputs/apk/debug/androidApp-debug.apk
kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk
```

校验：

```bash
BT=$ANDROID_SDK_ROOT/build-tools/36.0.0
$BT/apksigner verify --print-certs \
  kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk
$BT/aapt2 dump badging \
  kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk | head
```

`apksigner` 可能输出 `Signer #1 certificate SHA-256 digest:`，也可能输出
`V2 Signer: certificate SHA-256 digest:`；脚本校验时两种格式都要兼容。

## 3. GitHub Actions

仓库 Secrets 必须配置：

```text
KEYSTORE_BASE64     # base64 -w0 personal-release.jks
KEYSTORE_PASSWORD   # storePassword
KEY_ALIAS           # keyAlias，当前为 zaomeng
KEY_PASSWORD        # keyPassword
```

`main` 上满足路径条件且未跳过 CI 的 push，以及手动 `workflow_dispatch`，会启动此流程；测试失败或取消时不发布。流程如下：

1. 运行 Android app 的 `:app:androidApp:testDebugUnitTest`，并通过根任务 `:ciJvmTest` 自动运行所有 KMP JVM 测试；
   `.github/scripts/check_ci_jvm_tests.init.gradle` 按真实 `KotlinJvmTest` 类型核对任务图，遗漏任何任务都会失败；
   app 当前没有测试源码，该 Android 任务空跑不代表依赖库测试已执行；KMP 的 `commonTest` / `jvmTest` 由聚合入口覆盖，Android host/device 测试属于独立范围；
2. 从 secrets 还原 keystore；
3. 读取 `build.gradle.kts` 的基线 `versionCode` / `versionName`，自动生成本次版本：
   `versionCode = 基线 + GITHUB_RUN_NUMBER`，`versionName = <基线>.<GITHUB_RUN_NUMBER>`，
   并同步改写 `AppMetadata.kt`；
4. 构建签名 release；
5. 校验 APK 证书必须是 `f36ce6b8…`，并校验 keystore 本身也是该证书；
6. 从 APK 读取 `versionCode` / `versionName`；
7. 对比上一个 Release，用 `.github/scripts/release_notes.py` 把提交按类型整理成
   “新功能 / 修复 / 性能优化 / 体验优化”，构建、CI、文档和测试提交不计入；
8. 若 `v<versionName>` Release 不存在，创建新 Release 并上传 APK；
9. 若同一运行号重跑导致 Release 已存在，只保留 Actions 工件，不覆盖已发布版本。

因此通常的**代码、提示词或构建配置推送到 `main`**会触发测试；只有后续签名构建成功且对应 Release 不存在时才发布，不是每次推送都保证有新包。保持版本基线不回退时，递增的运行号会提高 CI `versionCode`；能否覆盖安装仍须核对手机上实际已装版本与证书。

纯说明文档（`*.md`、`docs/**`、`LICENSE`）的推送不会触发构建；如果修改文档后仍需要出包，
在 GitHub Actions 页面手动运行 `Android APK` 工作流即可（可勾选跳过测试）。

### 应用内更新

设置 → 应用与支持 → 检查更新读取 `https://api.github.com/repos/2004deng/zaomeng-personal/releases/latest`：

1. 只接受正式 Release，且必须能从正文解析出 `versionCode`（上面的发布模板已写入）；
2. 只有 `versionCode` 高于当前安装版本时才提示；草稿、预发布和非本仓库下载地址一律忽略；
3. APK 静默下载到缓存 `zaomeng-cache/updates/`，先写 `.part` 再原子改名，中断后按 `Range` 续传并校验大小；
   `res/xml/file_paths.xml` 的 `<cache-path>` 必须与该目录一致，否则 `FileProvider.getUriForFile` 会失败；
   下载中显示百分比与已下载/总字节；响应缺少 `Content-Length` 时用 Release 资产 `size` 作为总量；
4. 下载完成后通过 `FileProvider` 交给系统安装器，安装仍需用户在系统界面确认；Android 8+ 需要用户先在
   「安装未知应用」中允许造梦，未允许时点击安装会先跳到该设置页。

Release 正文的 `versionCode` 行是更新检查的契约，修改发布模板时要保留该行，否则新版本不会被提示。

### 只推源码，不触发发布

本仓库的 `Android APK` 工作流把 push 验证与自动发布串在一起。只获得提交/推送源码的许可时，不应默认触发发布：

1. 先在本地完成与改动风险相符的测试、编译和必要的 APK 验证。
2. 在推送的提交消息中包含 GitHub 支持的 `[skip ci]`，跳过该次 push 触发的 Actions；这是一次性控制，不修改仓库工作流。
3. 只推指定分支，不推标签；不要手动运行 `workflow_dispatch`，它仍会构建并发布，且不受该提交消息的 push 跳过规则约束。
4. 推送后核对远程分支 SHA，并记录本地验证证据与本次跳过 CI 的原因；不得把“跳过”写成“CI 验证通过”。

此方式也会跳过远程测试，不能代替本地验证；受保护分支的必需检查可能保持 Pending，遇到限制应停止并说明，不强推或关闭保护。需要发布时另行确认，再手动运行现有工作流。

### 版本基线

本地出新包或需要抬高版本基线时（例如大的功能节点），按下面步骤修改：

1. 修改 `kmp/app/androidApp/build.gradle.kts` 的 `versionCode` 和 `versionName`；
2. 同步 `AppMetadata.kt`；
3. 本地构建/验证；若需上传源码，再按已获授权的范围提交和推送，是否触发发布按上节处理。

注意：CI 自动版本号会高于本地 `build.gradle.kts` 的基线。若手机上已装 CI 包，
本地出包需要先把本地基线提高到不低于已安装的 `versionCode`，或卸载后重装。

## 4. 旧签名迁移

历史包可能使用过不同证书：

| 来源 | 证书 SHA-256 |
| --- | --- |
| 当前本地 / 当前 CI | `f36ce6b8…` |
| 旧 GitHub Release | `8fdcb3fd…` |
| 旧 debug 包 | `b9cfad34…` |

证书不同不能覆盖。迁移步骤：

1. 在旧版里逐个导出书卷包（`.zaomeng-run.zip`）；
2. 卸载旧应用；
3. 安装当前 `f36ce6b8…` 签名的新包；
4. 重新导入书卷包。

之后只要保持同一证书，直接覆盖安装即可。

## 5. 常见故障

| 现象 | 处理 |
| --- | --- |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 已安装包的证书不同，导出数据后卸载 |
| `INSTALL_FAILED_VERSION_DOWNGRADE` | 提高 `versionCode` |
| CI 报缺少 `KEYSTORE_BASE64` | 在仓库 Actions secrets 配置四个签名 secrets |
| CI 报证书指纹不一致 | 更新 secrets 为本地 `personal-release.jks` 与对应密码 |
| CI 报 `apk=EMPTY` | 检查 `apksigner` 输出格式，兼容 `Signer #1` 与 `V2 Signer` |
| 新版本没有 Release | 确认 `versionName` 已变；同版本已存在时只上传工件 |
