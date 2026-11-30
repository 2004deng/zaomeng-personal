# 造梦（个人自用 APK 版）

这是 [wkbin/zaomeng](https://github.com/wkbin/zaomeng) 的个人自用重构：**只保留 Android APK 一条交付路径**。
项目包含小说导入与人物蒸馏、多角色对话和剧情创作；Compose UI 与 Ktor + Room 后端都运行在手机中。

## 目录与阅读入口

| 想做什么 | 从哪里开始 |
| --- | --- |
| 找业务代码、模块和测试命令 | [KMP 工程说明](kmp/README.md)；源码位于 [kmp/](kmp/) |
| 查架构、接口、数据结构和设计记录 | [文档导航](docs/README.md) |
| 配置签名、构建与发布 APK | [构建与发布](docs/build-and-release.md) |
| 修改内置提示词 | [提示词维护说明](prompts/README.md)；源文件位于 [prompts/](prompts/) |
| 修改自动构建与发布流程 | [GitHub Actions 工作流](.github/workflows/) |
| 了解开发约束与安全规则 | [协作规范](AGENTS.md)与[安全政策](SECURITY.md) |

文档导航区分当前开发入口、设计决策和历史记录。旧审查报告中的问题状态需结合当前源码与验证结果核对。

## 这个版本改了什么

| 项 | 上游 | 本仓库 |
| --- | --- | --- |
| 交付端 | Android / 桌面 / iOS | 仅 Android APK |
| 桌面入口 `kmp/app/desktopApp` | 有 | 已删除 |
| iOS Xcode 工程 `kmp/iosApp` | 有 | 已删除 |
| 旧 Python 后端与 Web UI（`src/`、`tests/`、`scripts/` 等） | 保留作基线 | 已删除 |
| `zaomeng-skill`、官网 `website/`、示例插件 | 有 | 已删除 |
| 应用内更新 | 检查并下载作者 GitHub Release 的 APK | **已移除**（见下） |
| 桌面 / iOS / Pages / 旧 Python CI | 有 | 已删除，只保留 Android CI |
| 版本号 | `2.1.2` / code 11 | `2.1.5-personal` / code 16 |

打包进 APK 的提示词资源在 `kmp/app/shared/src/commonMain/composeResources/files/prompts` 与
`kmp/server/src/androidMain/assets`，两者仍需保持一致；仓库根的 `prompts/` 只是可编辑源目录。

## 小说人物识别

导入 TXT / EPUB 后，已配置模型且开启“导入后立即蒸馏”时，会自动识别主要人物并回填名单；可以手动增删，失败后可点“识别小说人物”重试。识别只使用开头、中间、末尾等位置的有界正文取样，最多建议 12 位人物，不保证覆盖全书所有配角。仅保存到书架时不会自动调用模型。已导入的书卷可在“继续蒸馏”页点击同一入口，从当前正文识别人物。

## 为什么删掉应用内更新

原版更新器把 `api.github.com/repos/wkbin/zaomeng/releases/latest` 写死，并只允许从
`github.com/wkbin/zaomeng/releases/download/` 下载安装包。个人自用版由自己签名，作者签名的 APK
无法覆盖安装，检查更新只会把安装引向失败。因此连同 `REQUEST_INSTALL_PACKAGES` 权限、
更新用 FileProvider 与相关界面一起移除；升级靠手动安装新包。

## 环境要求

- JDK 21（Gradle daemon 与 Kotlin/Java 目标都是 21）
- Android SDK：`compileSdk 37`、`targetSdk 36`、`minSdk 24`，以及对应 build-tools
- 首次在本机构建前，需要让 Gradle 找到 SDK：

```bash
# 二选一：环境变量，或 kmp/local.properties（该文件已被 git 忽略）
export ANDROID_SDK_ROOT=/path/to/android-sdk
# kmp/local.properties
# sdk.dir=/path/to/android-sdk
```

## 签名与覆盖安装

固定签名是覆盖安装的前提。仓库**不保存** keystore；请在 `kmp/` 下自建（两项都已 gitignore）：

```bash
cd kmp
keytool -genkeypair -v -keystore personal-release.jks -alias zaomeng \
  -keyalg RSA -keysize 2048 -validity 10000 -storetype PKCS12
cat > keystore.properties <<'EOF'
storeFile=personal-release.jks
storePassword=换成你的密码
keyAlias=zaomeng
keyPassword=换成你的密码
EOF
```

当前个人签名的证书 SHA-256：

```text
f36ce6b8f2b8df4a5eed38c3cc1d78f420c266d2f5d10729f2cde137ad5608dc
```

`kmp/app/androidApp/build.gradle.kts` 检测到 `keystore.properties` 时：

- `release` 使用该 keystore 签名；
- `debug` 也使用同一 keystore 签名，因此本地 debug、release 和 GitHub Actions 包可以互相覆盖。

GitHub Actions 使用同名 secrets：`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`。
CI 会校验证书指纹；secrets 与本地 keystore 不一致时直接失败，不会发布无法覆盖安装的包。

> 不同证书签名的包不能互相覆盖。旧 GitHub 包（证书 `8fdcb3fd…`）或旧 debug 包（`b9cfad34…`）
> 需要先导出书卷数据、卸载一次，再安装当前证书的新包；同证书之后的升级可直接覆盖。

完整流程见 [docs/build-and-release.md](docs/build-and-release.md)。

## 构建 APK

```bash
cd kmp

# 自用发布包（签名 + R8 压缩）
./gradlew :app:androidApp:assembleRelease

# 调试包（同一个 applicationId，使用同一证书；可直接覆盖正式包）
./gradlew :app:androidApp:assembleDebug
```

产物：

- `kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk`
- `kmp/app/androidApp/build/outputs/apk/debug/androidApp-debug.apk`

校验签名与内容：

```bash
$ANDROID_SDK_ROOT/build-tools/<版本>/apksigner verify --print-certs \
  kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk
$ANDROID_SDK_ROOT/build-tools/<版本>/aapt2 dump badging \
  kmp/app/androidApp/build/outputs/apk/release/androidApp-release.apk | head
```

## 测试

```bash
cd kmp
./gradlew :app:androidApp:testDebugUnitTest :app:androidApp:lintDebug
./gradlew jvmTest                      # 服务端/存储/解析等 JVM 回归测试
```

JVM 目标只用于跑这些回归测试，不产出可分发产物。

## 升级与版本号

`kmp/app/androidApp/build.gradle.kts` 里的 `versionCode` / `versionName` 是**版本基线**；
`kmp/ui/shared/.../AppMetadata.kt` 的 `VERSION_NAME`/`VERSION_CODE` 是「应用与支持」页展示用的副本。

GitHub Actions 每次推送 `main` 会自动生成该次构建的版本：

- `versionCode = 基线 + GITHUB_RUN_NUMBER`；
- `versionName = <基线>.<GITHUB_RUN_NUMBER>`，例如 `2.1.5-personal.42`；
- 同步改写 `AppMetadata.kt`，应用内显示的版本与 APK 一致；
- 每次推送都创建新的 `v<versionName>` Release；同一运行号重跑时只保留 Actions 工件，不覆盖已发布版本；
- Release 说明会按类型自动整理上一次 Release 以来的用户可见更新（新功能、修复、体验优化），构建与文档提交不计入；
- 纯说明文档（Markdown、`docs/`、`LICENSE`）的推送不触发构建，需要时可在 Actions 手动运行工作流。

因此日常推送无需手动改版本；只有在需要抬高基线（大的功能节点）时才同时递增
`build.gradle.kts` 的 `versionCode`/`versionName` 并同步 `AppMetadata.kt`。

注意：CI 包版本号高于本地基线。手机上装过 CI 包后，直接装本地低版本包会提示降级；
要给本地包覆盖安装，先提高本地基线到不低于已装版本，或卸载后重装。

## 已知限制

- 2.0.0 起与 1.5.0 及更早版本的数据不兼容；从旧版迁移要先在旧版导出书卷包（`.zaomeng-run.zip`）。
- 换 applicationId 或签名等于换一个应用，旧数据不会跟随。
- 旧 GitHub 包（`8fdcb3fd…`）或旧 debug 包（`b9cfad34…`）与当前证书不同，必须导出数据后卸载一次才能切到当前证书。
- APK 未按 ABI 拆分，包含全部原生库；如需减小体积可自行加 `ndk.abiFilters`，但会放弃其它架构设备。
- 上游工程质量守则仍在 `AGENTS.md`；其中与桌面/iOS/旧 Python 相关的条目已随代码删除同步更新。

## 许可证

上游为 AGPL-3.0，详见 `LICENSE`。自用改造不改变许可证义务。
