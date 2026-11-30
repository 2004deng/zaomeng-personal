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

CI 流程：

1. 跑 Android 单测和 JVM 回归；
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

因此**代码、提示词或构建配置的推送**都会产生一个唯一版本号和一个新的 `v<versionName>` Release，
新包的 `versionCode` 严格大于上一轮 CI 构建，可直接覆盖安装。

纯说明文档（`*.md`、`docs/**`、`LICENSE`）的推送不会触发构建；如果修改文档后仍需要出包，
在 GitHub Actions 页面手动运行 `Android APK` 工作流即可（可勾选跳过测试）。

需要抬高版本基线时（例如大的功能节点），仍按下面步骤修改：

1. 修改 `kmp/app/androidApp/build.gradle.kts` 的 `versionCode` 和 `versionName`；
2. 同步 `AppMetadata.kt`；
3. 提交并推送 `main`。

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
