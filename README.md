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
| 版本基线 | `2.1.2` / code 11 | `2.1.10-personal` / code 51 |

打包进 APK 的提示词资源在 `kmp/app/shared/src/commonMain/composeResources/files/prompts` 与
`kmp/server/src/androidMain/assets`，两者仍需保持一致；仓库根的 `prompts/` 只是可编辑源目录。

## 小说人物识别

导入 TXT / EPUB 后，已配置模型且开启“导入后立即蒸馏”时，会自动识别主要人物并回填名单；可以手动增删，失败后可点“识别小说人物”重试。识别只使用开头、中间、末尾等位置的有界正文取样，最多建议 12 位人物，不保证覆盖全书所有配角。仅保存到书架时不会自动调用模型。已导入的书卷可在“继续蒸馏”页点击同一入口，从当前正文识别人物。

## 蒸馏停止与失败恢复

书卷详情和书架支持确认后停止蒸馏。停止请求发出后显示“正在停止”，直到后台请求与任务真正退出才显示“已停止”；已经落盘的人物资料保留。详情中的“继续未完成人物”只处理未完成名单，“单独重试关系图”只调用关系生成，不重新蒸馏人物。人物或关系阶段失败会显示为“部分完成”，并保留各自的错误与恢复入口。进程中断后同样可以继续；只有一位人物时关系图显示“无需生成”。

## 聊天发送失败保留

尝试发送的内容按会话暂存于本机。失败后保留气泡，可选择“重新发送”“编辑”或“删除”；重发沿用同一 operation ID 与原请求参数。重新打开会话会先核对原发送回执，已提交时恢复本地结果，尚未确认时继续保留并提供核对入口，不自动重发。删除只移除本地未发送消息，不删除已提交历史。暂存只记录已经尝试发送的内容，不随书卷包导出；普通输入草稿另按会话保存在本机，见下一节。

## 普通聊天停止与草稿

生成回复时发送按钮变为“停止”。点击后立即停止接收并核对本轮结果：服务器已提交时恢复这一轮回复；未提交时保留为可重试的失败消息；仍在生成时保留“核对结果/恢复会话”入口，不重复发送。

生成期间可以继续编辑下一条：输入框、@ 提及、输入模式和回复节奏都可用，当前轮完成后草稿仍在输入框里，可以直接发送。结果未知或正在恢复时输入会暂时冻结，避免覆盖待核对的内容。

输入内容和输入模式按会话保存在本机，重新打开该会话会恢复；清空输入或删除会话/书卷时一并清除。草稿与“发送失败保留”的暂存相互独立：刚发出的内容进入暂存记录，下一条草稿单独保存，因此重试或断线恢复都不会清掉正在写的下一句；把失败消息“编辑”回输入框时也会保留这段内容。

## 对话描写细节

提示词要求角色的台词、动作、感受与心理按当下这一拍自然穿插，不强制每一句都配括号小动作，也不要求每轮把旁白、动作、感受和内心写齐。小动作可以贴近台词，交互与关键动作按分量写清准备、先后和可见后果；同一角色的连续描写放在同一条回复内，需要时自然分段。叙述与台词混写时，提示词要求台词放进中文引号，方便区分动作和说话。旁白用于气氛、停顿、空间连续与场景变化，不靠强加危机或闯入来凑进展；用“旁白”输入时，提示词要求回复先从你的旁白接一段场景描写，再写人物反应。

读心开关决定提示词采用的视角：关闭时要求采用外部观察视角，只写可观察的动作、神态、语气与环境，旁人只能根据自己的观察推测；开启时允许正在回应的 NPC 写出有当下诱因的有限视角心理，并保留第一人称短独白（最多 50 个 UTF-16 单元，生成中与保存时按同一上限截断，组合表情仍可能被截开）。读者看到某人的内心，不代表其他角色知道。“重新生成”和“生成修正版”沿用当前会话的读心状态。读心关闭时，模型多写的独立内心字段不会显示或保存，剧情导演、联想选项、深度复核与之后新生成的会话摘要也不读取历史消息里的内心字段；开启读心期间已经生成的会话摘要不会因关闭而重写，仍可能间接带入内心信息。续写建议是替你写下一句，无论开关如何都不读取历史消息里的 NPC 内心字段，但仍会读取会话摘要。

提示词要求不代写读者控制人物的台词、动作、感受或决定；NPC 的邀请、递物、靠近只是意图和尝试，是否回应仍由用户决定。描写方式、正文视角与用户控制权都属于提示词约束，模型仍可能违反；越界时可以重新生成，或用“纠正事实”写明实际发生的事。“简短”“正常”“细腻”三档只调整展开程度，不改变视角、读心与用户控制权规则。

## 对话事实纠错

长按一条已提交的聊天消息，选择“纠正事实”，填写正确内容，再选择“仅当前分支”或“本书全部会话”。可以搜索并勾选冲突的固定记忆、自动记忆或剧情事实；不勾选时只添加正确事实规则。保存和撤销均在本机完成，不额外调用模型。

在“会话工具 → 事实纠错 → 查看纠错记录与撤销”管理记录。纠正会在后续生成时优先于旧历史和资料；原聊天记录仍保留，撤销不覆盖后续编辑。新分支按保留的来源轮次继承分支纠错，并可独立撤销。书卷通用纠正会显示在剧情事实和时间线中。模型仍需遵循纠正规则，已经生成的台词不会自动重写。

## 模型兼容与参数覆盖

模型档案的高级设置支持手动选择输出 Token 参数（自动 / `max_tokens` / `max_completion_tokens`）、JSON 输出模式（自动 / 原生 JSON / 仅提示词）及可选温度（0–2）。温度留空沿用各任务默认值，手动值覆盖该档案的正式请求与测试；最大输出 Token 是硬上限，0 表示不额外限制。

连接测试与能力检测使用编辑中的配置，并与正式请求共用参数解析。能力检测会发起多次模型请求、消耗少量 Token；探测预算受档案硬上限约束，过小上限或高推理预算可能导致失败。多角色 NDJSON 聊天始终不发送要求单对象的 JSON 参数。

上游 SSE 支持多行 `data:`、错误事件和常见错误响应；HTTP 200 中的上游错误不会被当成连接成功或成功的空回复，429 会提示等待及减少并发。协议范围仍为 OpenAI 兼容服务；Anthropic 原生协议未实现。详细规则见[模型设置接口](docs/server-api.md#9-模型设置)。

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

GitHub Actions 在 `main` 上收到满足路径条件、且未跳过 CI 的推送后，测试通过才构建并发布；实际运行时自动生成该次构建的版本：

- `versionCode = 基线 + GITHUB_RUN_NUMBER`；
- `versionName = <基线>.<GITHUB_RUN_NUMBER>`，例如 `2.1.5-personal.42`；
- 同步改写 `AppMetadata.kt`，应用内显示的版本与 APK 一致；
- 成功构建且对应 Release 不存在时创建新的 `v<versionName>` Release；同一运行号重跑时只保留 Actions 工件，不覆盖已发布版本；
- Release 说明会按类型自动整理上一次 Release 以来的用户可见更新（新功能、修复、体验优化），构建与文档提交不计入；
- 纯说明文档（Markdown、`docs/`、`LICENSE`）的推送不触发构建，需要时可在 Actions 手动运行工作流。

源码推送和发布是不同授权。只同步源码、不发布时，应先完成本地验证，再使用提交消息 `[skip ci]` 跳过该次 push 工作流；不要手动触发会发布的 `Android APK` 工作流。操作细节与边界见[构建与发布](docs/build-and-release.md#3-github-actions)。

因此日常 CI 出包无需手动改版本；本地出新包或需要抬高基线时，应同时递增
`build.gradle.kts` 的 `versionCode`/`versionName` 并同步 `AppMetadata.kt`。

注意：CI 包版本号高于本地基线。手机上装过 CI 包后，直接装本地低版本包会提示降级；
要给本地包覆盖安装，先提高本地基线到不低于已装版本，或卸载后重装。

## 已知限制

- 2.0.0 起与 1.5.0 及更早版本的数据不兼容；从旧版迁移要先在旧版导出书卷包（`.zaomeng-run.zip`）。
- 换 applicationId 或签名等于换一个应用，旧数据不会跟随。
- 旧 GitHub 包（`8fdcb3fd…`）或旧 debug 包（`b9cfad34…`）与当前证书不同，必须导出数据后卸载一次才能切到当前证书。
- APK 未按 ABI 拆分，包含全部原生库；如需减小体积可自行加 `ndk.abiFilters`，但会放弃其它架构设备。
- 聊天草稿和发送暂存只保存在本机 DataStore；卸载应用、清除数据或在另一台设备打开不会带上。
- “停止”只停止本机接收并核对回执，服务商侧在取消后可能仍继续计费或完成本轮。
- 上游工程质量守则仍在 `AGENTS.md`；其中与桌面/iOS/旧 Python 相关的条目已随代码删除同步更新。

## 许可证

上游为 AGPL-3.0，详见 `LICENSE`。自用改造不改变许可证义务。
