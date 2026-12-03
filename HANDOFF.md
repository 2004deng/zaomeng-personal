# 会话交接文档（造梦 / zaomeng-personal）

> 生成时间：2026-12-03 10:52（Asia/Shanghai）
> 仓库：`/root/workspace/zaomeng-personal`
> 分支：`main`；本轮接手基线：`98679fa`（接手时与本地 origin/main 引用一致）；最新状态见第 10 节。
> 用途：给新会话接手用。先读本文 + 根目录 `AGENTS.md`（以及 `kmp/server/AGENTS.md`）。

---

## 0. 新会话启动清单

1. `cd /root/workspace/zaomeng-personal`，执行 `git status --short`、`git diff --stat`。
2. 读根目录 `AGENTS.md` 与 `kmp/server/AGENTS.md`，遵守其中的模块边界、提示词同步、版本与密钥规则。
3. 读本文件第 1～3 节，确认哪些改动已提交、哪些还未提交。
4. 不要覆盖、还原或删除与本任务无关的用户改动；未经用户明确要求，不要 commit / push。
5. 构建和测试都在 `kmp/` 目录下运行 Gradle。

可直接发给新会话的一句提示：

> 请阅读仓库根目录的 HANDOFF.md 和 AGENTS.md，按交接文档继续；先看本地提交 e856d04 和未跟踪的 HANDOFF.md，不要覆盖工作区。

---

## 1. 当前状态摘要

- 当前 HEAD：`98679fa 模型配置`（2026-12-03 09:58 +0800），与 `origin/main` 同步。已包含：
  - 早前 `f44899e` 的聊天核对 / 能力探测误判 / docs/agents 修复；
  - `e856d04` 的连接测试修复与模型设置错误中文化；
  - 第 8 节的日日新 6 模型目录更新；
  - 本交接文档首次提交。
- 未提交（进行中）：4 个对话输出约束文件 + 本次 HANDOFF 更新，详见第 9 节。
- 本会话未执行 `git push`；HEAD 已与远端同步。
- 工作区没有 `.jks`、密钥或签名文件改动。

---

## 2. 已完成工作与根因

### 2.1 聊天卡在“已保留上次发送，正在核对结果”

**根因**
- 发送前会把待发记录（outbox，含 operationId）持久化；重开会话后 UI 恢复到“结果未知”状态，并自动核对一次。
- 核对时如果服务端回执仍是 `GENERATING / COMMITTING`，旧逻辑只提示“仍在处理中”就返回，卡片保留初始文案；服务重启后 `COMMITTING` 回执可能长期不结束。
- 网络等原因导致核对请求失败时，也没有更新卡片状态文案。

**修复**
- `ChatViewModel.reconcileUnknownSend` 遇到非终态回执且本地有待发记录时，用原 `operationId` 重放同一次发送；服务端会安全接管并完成已保存结果，不会重复生成一轮回复。
- 若回执仍无法恢复或核对请求失败，卡片文案会更新为“可再次核对”，不再一直显示初始核对文案。
- 关键文件：
  - `kmp/feature/dialogue/src/commonMain/kotlin/top/wkbin/zaomeng/feature/chat/ChatViewModel.kt`
  - `kmp/feature/dialogue/src/commonMain/kotlin/top/wkbin/zaomeng/feature/chat/internal/ChatStreamEngine.kt`（既有重放/提交逻辑，本次未大改）
  - `kmp/feature/dialogue/src/jvmTest/.../ChatFailedSendTest.kt`
- 回归用例：`reconciliation replays the same operation when its receipt is still generating`，已通过。

### 2.2 模型能力探测把限流/故障当成“不支持”

**根因**
- `LlmClient.detectCapabilities` 内部把任何非 2xx、解码失败都吞成 `null`，429/401/超时和参数拒绝无法区分。
- 失败后仍继续发后续探测请求，既浪费配额，又把“没测到”显示成“不支持”。
- 探测报告会无条件把推荐值写回客户端编辑草稿，即使 `report.ok == false`。

**修复**
- 探测请求返回结构化结果（成功 / 失败 + HTTP 状态 + 消息）；429、408、5xx、网络错误会停止剩余探测，并标记为 `unknown`；只有接口明确拒绝参数时才标记 `unsupported`。
- `ModelCapabilityReportDto` 新增/使用状态字段：
  `ttft_observed`、`stream_status`、`true_streaming_status`、`structured_adherence_status`、`response_format_status`、`token_parameter_status`。
- 设置页把“未观测 / 未知 / 明确不支持”分开显示，TTFT 未收到内容时显示“未观测”。
- 失败报告不改变编辑草稿；“应用推荐配置”只在成功且必要条件已确认时可用。
- 关键文件：
  - `kmp/server/llm/src/commonMain/.../LlmClient.kt`
  - `kmp/core/contracts/src/commonMain/.../ModelContracts.kt`
  - `kmp/feature/settings/src/commonMain/.../ModelProfileEditorViewModel.kt`
  - `kmp/feature/settings/src/commonMain/.../ModelSettingsScreen.kt`
  - `docs/server-api.md`
- 回归用例：
  - `ModelCompatibilityTest`：首个请求 429 时只发 1 次探测且状态为 unknown；
  - `ModelProfileParametersTest`：失败报告不覆盖设置；应用按钮相关防护。

### 2.3 连接测试失败被显示为“连接成功”（已提交于 e856d04）

**根因**
- 服务端 `/api/settings/model/test` 无论成功失败都返回 HTTP 200，用响应体 `ok` 表达结果；两个客户端 ViewModel 都没检查 `ok`，直接显示“连接成功：…”。

**修复**
- `ModelProfileEditorViewModel.testConnection` 与旧版 `SettingsViewModel.testConnection` 现在检查 `tested.ok`；失败时把服务端 `message` 显示为错误，成功才显示“连接成功”。
- 回归用例：
  - `failed connection test is shown as an error instead of success`
  - `settings shortcut reports failed connection test as an error`

### 2.4 按手册校准日日新接入（已提交于 e856d04）

手册来源（本会话附件，可能不持久）：
`/root/.dsh/attachments/v1/files/9b/9b657b0f8d466aa26a1c99132a3c3459f0421718b7c71352c2b3b0cd800ef02d/日日新各模型接入配置手册.md`

**平台基本配置**
- Base URL：`https://token.sensenova.cn/v1`；OpenAI Chat Completions 兼容；Bearer API Key。
- 对话端点：`POST /chat/completions`；模型列表：`GET /models`。
- token 参数统一用 `max_tokens`（当前实现已如此）。
- 流式：`stream: true`，可带 `stream_options.include_usage`（已为 sensenova 启用）。
- role 只用 `system/user/assistant/tool`；不要用 `developer`（当前应用未用）。
- `thinking` 必须是对象：`{"type":"enabled"|"disabled"}`，不能传字符串或布尔值。
- `reasoning_effort` 常用 `low/medium/high/xhigh/none`，默认 `high`；`minimal` 不接受；各模型支持档位不同。

**模型目录（已补齐为 7 个对话模型）**
目录位置：`kmp/feature/settings/src/commonMain/.../SettingsViewModel.kt` 中 `modelCatalogs` 的 `sensenova` 项。

| model | 思考内容字段 | 说明 |
|---|---|---|
| `sensenova-6.8-flash-lite` | `reasoning` | 唯一支持图片输入；max_tokens 硬上限 65536；默认思考开启 |
| `deepseek-v4-flash` | `reasoning_content` | 支持 thinking on/off；`reasoning_effort: max` 返回 400，需收敛为 xhigh |
| `deepseek-flash` | `reasoning_content` | 参数先按 v4-flash 试；高峰期易限流 |
| `deepseek-v4.1-flash` | 文档称 `thinking` 对象 | 测试 Key 可能 403（套餐未开通）；文档支持 max |
| `deepseek-v4-pro` | `reasoning_content` | 思考很耗 token；128 max_tokens 可能几乎耗尽 |
| `glm-5.2` | `reasoning_content` | 实测支持 `reasoning_effort: max`；thinking disabled 实测有效 |
| `kimi-k3` | `reasoning_content` | 明显偏慢；超时建议 ≥60 秒；思考档位资料不足 |

**本次对齐内容**
- 模型目录新增 `deepseek-flash`、`deepseek-v4.1-flash`。
- `glm-5.2`、`deepseek-v4.1-flash` 保留 `max` 思考档；其余模型 `max` 收敛为 `xhigh`。
- 设置页思考档位为这两个模型显示“最强（max）”。
- `StreamDelta` 新增 `reasoning` 字段，流式消费时优先 `reasoning_content`，回退 `reasoning`（兼容 Flash-Lite）。
- 日日新流式请求启用 `stream_options.include_usage`。
- 回归测试：
  - `LlmClientRequestTest`（max 映射、stream usage）；
  - `ModelSseTest`（Flash-Lite `reasoning` 解码）；
  - `ModelReasoningCapabilitiesTest`（目录与档位）。

**刻意未做 / 需新会话决定**
- 未做 Base URL 自动补 `/v1`；目录预设已带 `/v1`，但用户手填 `https://token.sensenova.cn` 会 404，可后续加规范化。
- 未提高应用档案 `max_tokens` 的 0..16000 上限；手册里 flash-lite 可到 65536、glm 到 128K，但应用当前对话预算上限也是 16000，属产品限制。
- 未处理“JSON 模式不建议和思考同开”的联动；当前单对象任务仍按配置启用 `response_format`。
- 未接入日日新图像模型（`sensenova-u1.5-lite` / `sensenova-u1-fast` 走 images 接口，不属于对话接入）。
- `deepseek-v4.1-flash` 需要在控制台开通，否则实际调用 403，这是账号权限问题，不是代码问题。

---

## 3. 本会话改动归属（e856d04）

`git show --stat e856d04` 摘要：10 files changed, 165 insertions(+), 53 deletions(-)。
这 10 个文件已提交在本地 `e856d04`（尚未推送）；`HANDOFF.md` 是本会话新增的未跟踪文件。

（注意：新会话打开时以 `git status` / `git log` 的当时状态为准。）

| 文件 | 改动 |
|---|---|
| `kmp/feature/settings/.../ModelProfileEditorViewModel.kt` | 连接测试检查 `ok`；日日新思考档位 max 选项 |
| `kmp/feature/settings/.../ModelSettingsScreen.kt` | max 档标签；未知能力状态显示；连接结果展示配合 |
| `kmp/feature/settings/.../SettingsViewModel.kt` | 连接测试检查 `ok`；日日新目录补 2 个模型 |
| `kmp/feature/settings/src/commonTest/.../ModelProfileParametersTest.kt` | 连接失败回归用例 + 测试假仓库支持配置结果 |
| `kmp/feature/settings/src/commonTest/.../ModelReasoningCapabilitiesTest.kt` | 目录 7 模型断言；glm/4.1 max 档断言 |
| `kmp/server/llm/.../LlmClient.kt` | max 映射；`reasoning` 字段；SSE usage |
| `kmp/server/llm/src/commonTest/.../LlmClientRequestTest.kt` | max 映射与 stream usage 回归 |
| `kmp/server/llm/src/commonTest/.../ModelSseTest.kt` | Flash-Lite reasoning 解码回归 |
| `kmp/server/src/commonMain/.../SettingsManagementRoute.kt` | 模型设置错误文案中文化 |
| `kmp/server/src/commonMain/.../SettingsManagementService.kt` | 校验/密钥错误中文化 |

注意：`f44899e`（origin/main）已包含更早的聊天/能力探测/docs/agents 改动；`e856d04`（本地领先 1 个提交）包含上面 10 个文件。

---

## 4. 验证记录

在 `/root/workspace/zaomeng-personal/kmp` 下执行：

已通过：

```bash
# 聊天核对重放回归（强制执行过）
./gradlew :feature:dialogue:jvmTest --tests 'top.wkbin.zaomeng.feature.chat.ChatFailedSendTest' --no-daemon --stacktrace --console=plain

# 设置模块：连接测试、能力检测草稿、日日新档位
./gradlew :feature:settings:jvmTest \
  --tests 'top.wkbin.zaomeng.feature.settings.ModelProfileParametersTest' \
  --tests 'top.wkbin.zaomeng.feature.settings.ModelReasoningCapabilitiesTest' \
  --no-daemon --stacktrace --console=plain

# 模型请求参数 / SSE reasoning / 兼容性
./gradlew :server:llm:jvmTest \
  --tests 'top.wkbin.zaomeng.ktor.services.LlmClientRequestTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.ModelSseTest' \
  --no-daemon --stacktrace --console=plain

./gradlew :server:jvmTest --tests 'top.wkbin.zaomeng.ktor.services.ModelCompatibilityTest' \
  --no-daemon --stacktrace --console=plain

# Android debug 构建（与上面的 ModelCompatibilityTest 同一次运行，12m58s）
./gradlew :app:androidApp:assembleDebug --no-daemon --stacktrace --console=plain
```

说明：
- Android `assembleDebug` 通过；之后只新增了一行 SenseNova `stream_options.include_usage` 条件，该行已通过 `:server:llm:jvmTest` 编译/测试，建议提交前再跑一次完整构建确认。
- 更早一次完整 `:server:jvmTest` 曾出现 2 个与本次无关的失败：
  - `ModelRequestTimeoutTest`（HttpRequestTimeoutException）
  - `PluginBuilderServiceTest`（UncaughtExceptionsBeforeTest）
  两个类单独运行均通过，判断是全量并行/负载下的偶发；新会话若再遇到，先单独复跑这两个类，不要直接归因于模型设置改动。
- `git diff --check` 通过。
- 没有用真实模型 Key 做过线上请求；所有验证基于本地 JVM 测试 + 本地 HTTP 假服务。

---

## 5. 已知问题与风险

1. **完整 server 测试套件偶发失败**：见第 4 节两个类；单独跑通过。
2. **本机 Gradle 构建很慢**：Android 构建可能 10 分钟以上；不要并行跑多个 Gradle 构建，避免互相拖慢。
3. **连接测试响应是 200 + `ok=false`**：如果后续改服务端语义，客户端两处都要同步改。
4. **日日新 `max` 档不是所有模型都支持**：代码按模型名收敛；新增模型时要同步更新 `senseNovaReasoningParams` 和 `modelReasoningEfforts`。
5. **Flash-Lite 思考字段**：手册写 `reasoning`，其余模型 `reasoning_content`；当前流式已兼容两者，非流式响应未专门展示 thinking。
6. **Kimi 思考档位资料不足**：UI 只给 auto/off；如实际 400，需要再按实测调整。
7. **应用 `max_tokens` 上限 16000**：低于手册中部分模型能力，是当前产品约束，不是 bug。
8. **未推送**：`f44899e` 已在 origin/main；本地 `e856d04`（模型接入改动）尚未推送，是否 push 由用户决定。

---

## 6. 建议的下一步

1. **先审最近一次提交 e856d04**：`git show e856d04` / `git diff f44899e..e856d04`，确认连接测试修复和日日新对齐符合预期。
2. **推送前验证**：
   ```bash
   ./gradlew :server:llm:jvmTest :feature:settings:jvmTest :server:jvmTest \
     --tests 'top.wkbin.zaomeng.ktor.services.LlmClientRequestTest' \
     --tests 'top.wkbin.zaomeng.ktor.services.ModelSseTest' \
     --tests 'top.wkbin.zaomeng.ktor.services.ModelCompatibilityTest' \
     --tests 'top.wkbin.zaomeng.feature.settings.ModelProfileParametersTest' \
     --no-daemon --stacktrace --console=plain
   ./gradlew :app:androidApp:assembleDebug --no-daemon --stacktrace --console=plain
   ```
3. **真机/真实 Key 验证**（当前未做）：
   - 聊天：生成中断网/杀进程/重启 App，确认不再卡在“正在核对结果”，且不会重复生成。
   - 日日新：用有效 Key 创建档案，跑“一键检测”；观察 429 是否停止探测、Flash-Lite 思考内容是否显示、GLM `max` 是否生效；`deepseek-v4.1-flash` 403 时去控制台开通。
4. **可选的后续优化**：
   - Base URL 自动补 `/v1`；
   - 按 provider/model 提高 max_tokens 上限；
   - 思考模式下 JSON 约束的联动策略；
   - 为连接测试/能力检测增加“耗时/状态”展示或真实设备冒烟测试。
5. **工程交接配置**：
   - `docs/agents/issue-tracker.md`：本仓库用 GitHub Issues（`gh`）；
   - `docs/agents/triage-labels.md`：默认五角色标签；
   - `docs/agents/domain.md`：single-context，根 `GLOSSARY.md` + `docs/adr/`；
   - GitHub 上已创建 triage 五标签与 `wayfinder:*` 五标签。

---

## 7. 环境与约束

- 运行在 Android 手机上的 Ubuntu 24.04（proot），没有可用沙箱后端；DSH 使用 `danger-full-access`，审批已关闭。
- JDK 21、Android SDK 已配置；Gradle 命令都在 `kmp/` 下运行。
- 默认工作目录：`/root/workspace/zaomeng-personal`。
- 手机屏幕小，回复简洁；代码/文档用中文。
- 不要提交签名文件、密钥、数据库或构建产物；不要用破坏性 Git 命令清理工作区。
- 提示词同步：`kmp/app/shared/.../composeResources/files/prompts/**` 与 `kmp/server/src/androidMain/assets/**` 改一侧必须同步另一侧。

---

## 8. 最新补充（2026-12-03 09:55）：日日新目录按应用拉取列表更新

用户从应用「编辑模型档案 → 拉取模型列表」拿到的最新日日新可用模型（6 个），当前已按此更新内置目录：

| model | 类型 | 说明 |
|---|---|---|
| `deepseek-flash` | 对话 | 保留 |
| `glm-5.3` | 对话 | 替代原 `glm-5.2`；思考档位按 glm-5.x 处理，支持 `max` |
| `kimi-k3` | 对话 | 保留；仍只提供 auto/off |
| `sensenova-6.8-flash` | 对话 | 新增；按 sensenova-* 处理，reasoning_effort 控制思考 |
| `sensenova-6.8-flash-lite` | 对话 | 保留；思考内容字段 `reasoning` |
| `sensenova-u1.6-lite` | 图像 | 新增为目录展示项，`chatSupported=false`，选择列表中标注“图像模型，暂不支持对话”，不能被选作对话档案 |

**本次改动（已提交于 98679fa，7 个文件）**

- `kmp/feature/settings/.../SettingsViewModel.kt`：替换 sensenova 预设目录；`ModelChoice` 增加 `chatSupported` 标记。
- `kmp/feature/settings/.../ModelSettingsScreen.kt`：图像模型在选择列表中显示说明且不可选中。
- `kmp/feature/settings/.../ModelProfileEditorViewModel.kt`：GLM 思考档位从精确 `glm-5.2` 改为 `glm-5.` 前缀，兼容 5.3。
- `kmp/feature/settings/src/commonTest/.../ModelReasoningCapabilitiesTest.kt`：新的 6 模型目录断言；glm-5.3 max 档；图像模型非对话断言。
- `kmp/feature/settings/src/commonTest/.../ModelSelectionChoicesTest.kt`：图像模型 `chatSupported` 在合并列表中保留的断言。
- `kmp/server/llm/.../LlmClient.kt`：GLM max 规则改为 `glm-5.` 前缀。
- `kmp/server/llm/src/commonTest/.../LlmClientRequestTest.kt`：测试改用 `glm-5.3`。

**移除的旧预设**

- `deepseek-v4-flash`、`deepseek-v4.1-flash`、`deepseek-v4-pro`、`glm-5.2` 不再出现在内置预设中。
- 已有的旧档案不会被自动删除；如果其 model 不在新预设里，编辑页会按“自定义”模型显示，仍可手动保存/使用。

**验证**

```bash
# 已通过（目录与档位）
./gradlew :feature:settings:jvmTest \
  --tests 'top.wkbin.zaomeng.feature.settings.ModelReasoningCapabilitiesTest' \
  --tests 'top.wkbin.zaomeng.feature.settings.ModelSelectionChoicesTest' \
  :server:llm:jvmTest --tests 'top.wkbin.zaomeng.ktor.services.LlmClientRequestTest' \
  --no-daemon --stacktrace --console=plain

# 已通过（33s，增量）
./gradlew :app:androidApp:assembleDebug --no-daemon --stacktrace --console=plain
```

**限制**

- `sensenova-u1.6-lite` 只做目录展示；应用当前没有图像生成功能，选中它没有意义，所以选择行被禁用并显示说明。
- 新模型的具体上下文长度、max_tokens、思考内容字段未拿到官方逐项文档；`sensenova-6.8-flash` 暂按 6.8 同族规则处理，`glm-5.3` 暂按 glm-5.2 规则处理。后续如拿到新版手册，应再校准这些细节。
- 旧的 `deepseek-v4.1-flash` 相关代码和测试仍保留（通用规则），只是不再作为内置预设展示。
---

## 9. 最新交接（2026-12-03 10:52）：对话输出约束强化（未提交）

> 本节记录接手时的未提交改动，优先于第 1、6、8 节；本轮审阅和后续优化见第 10 节。

**目标**
把“旁白/场景提示不应有内心独白”从提示词规则落到运行时，避免模型误填时 UI 仍显示场景内心。

**已完成的改动（4 个文件）**
- `kmp/server/llm/.../DialogueResponseParser.kt`：最终解析时，若 canonical speaker 是 `旁白`/`场景提示`，强制 `inner_thought = null`。
- `kmp/server/src/commonMain/.../DialogueStreamService.kt`：`filterDialogueStreamEvents` 流式阶段过滤掉旁白/场景提示的 `inner_thought` 增量。
- `kmp/server/src/jvmTest/.../DialogueResponseParserTest.kt`：新增 `narration never carries inner thought`。
- `kmp/server/src/jvmTest/.../DialogueStreamSpeakerFilterTest.kt`：新增 `scene speakers never stream inner thought`；测试 helper 支持 `field`。

**已验证**
```bash
./gradlew :server:jvmTest \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueResponseParserTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueStreamSpeakerFilterTest' \
  --rerun --no-daemon --stacktrace --console=plain
# BUILD SUCCESSFUL；测试报告确认新增用例已执行

./gradlew :server:compileAndroidMain --no-daemon --stacktrace --console=plain
# BUILD SUCCESSFUL in 44s
```
`git diff --check` 通过。

**当前未提交文件（5 个）**
- 上述 4 个对话约束文件；
- `HANDOFF.md`（本次更新）。

**新会话接手步骤**
1. `cd /root/workspace/zaomeng-personal && git status --short && git diff`，审阅 4 个对话改动。
2. 如需提交：用户明确同意后再 commit；不要自行 push。建议提交信息：`强化对话输出约束：旁白不携带内心独白`。
3. 提交前可再跑一次完整验证：
   ```bash
   ./gradlew :server:jvmTest :server:compileAndroidMain --no-daemon --stacktrace --console=plain
   ```
   已知全量 `:server:jvmTest` 偶发失败 `ModelRequestTimeoutTest` / `PluginBuilderServiceTest`，单独复跑可通过，不要直接归因本次改动。
4. 如需更完整的出包验证，再跑 `:app:androidApp:assembleDebug`。

**尚未做 / 可选后续**
- 临时 NPC 规则与运行时白名单不一致：提示词允许模型命名一个新临时 NPC，但最终解析只接受 `allowed_responders + 旁白/场景提示`，新名字会被过滤。需要决定是改提示词（改为旁白转述）还是扩展白名单。
- `response_limit` 目前只写在提示词里，解析器没有硬性截断回复条数；如要强约束需在提交前加 cap。
- `parseSingleSpeakerPlainText` 目前只有测试使用，生产路径未调用；可考虑删除或在非流式路径明确启用。
- 没有真实设备验证这次场景内心过滤的 UI 表现；建议发一条带 `inner_thought` 的旁白回复做冒烟。

---

## 10. 本轮接续（2026-12-03）：团队审阅与可选优化

> 本节优先于前面各节的历史状态。用户已明确授权先审阅并提交输出约束改动，然后继续第 9 节优化；未授权推送。

### 第一批：旁白与场景提示内心约束

- 团队按规范与需求两条线独立审阅。需求轴通过；规范轴发现装饰名在流式与最终解析之间不一致，已修复。
- 新增 `DialogueSpeakerContract.kt`，两条路径共用去括号、标点、空白及大小写的名称规范化；场景发言共用内心过滤判定，流式场景 role 统一为 `scene`。
- 测试补齐两种场景 speaker、装饰名、正文保留及角色内心保留；同步 `docs/server-api.md` 的行为说明。
- 已通过：解析器、流式过滤和流式增量投影定向 JVM 回归，以及 `:server:compileAndroidMain`（1m 2s）。
- 完整 `:server:jvmTest` 执行 347 项，1 失败、1 跳过：`PluginBuilderServiceTest` 复现交接中已有的 `UncaughtExceptionsBeforeTest`。报告内抑制异常来自读心测试的派生后台 worker 在临时目录删除后写回 receipt，不是旁白断言失败。该失败类单独 7 项复跑通过；未修改相关生产逻辑。
- 后续：统一临时 NPC 提示规则、加入回复条数硬上限、移除未使用的纯文本解析入口，再统一回归。真实设备 UI 冒烟尚未执行。

