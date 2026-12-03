# 会话交接文档（造梦 / zaomeng-personal）

> 更新时间：2026-12-03（Asia/Shanghai；客户端增量展示验收收尾）
> 仓库：`/root/workspace/zaomeng-personal`
> 分支：`main`；历史接手基线：`98679fa`；前两批本地提交：`044edde`、`ab42d8c`；最新状态与验证以第 11 节为准。
> 用途：给新会话接手用。先读本文第 11、10 节 + 根目录 `AGENTS.md`，再读目标目录最近的 `AGENTS.md`；前面章节保留历史记录。

---

## 0. 新会话启动清单

1. `cd /root/workspace/zaomeng-personal`，执行 `git status --short`、`git diff --stat`。
2. 读根目录 `AGENTS.md` 与 `kmp/server/AGENTS.md`，遵守其中的模块边界、提示词同步、版本与密钥规则。
3. 先读第 11 节确认客户端验收和设备限制，再读第 10 节的两批后端改动；更早章节保留历史，不代表当前 HEAD。
4. 不要覆盖、还原或删除与本任务无关的用户改动；未经用户明确要求，不要 commit / push。
5. 构建和测试都在 `kmp/` 目录下运行 Gradle。

可直接发给新会话的一句提示：

> 请先阅读仓库根目录 HANDOFF.md 第 11、10 节、AGENTS.md 和目标目录最近的 AGENTS.md，再核对 git status 与 git log；前两批提交为 044edde、ab42d8c，客户端验收与设备限制见第 11 节，不要自行 push 或覆盖工作区。

---

## 1. 接手时状态摘要（历史，最新以第 10 节为准）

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

> 本节优先于前面各节的历史状态。用户已明确授权先审阅并提交输出约束改动，然后完成第 9 节三项优化，分别本地提交；未授权推送。lead 只负责沟通，dialogue-owner 已完成实现、集成和串行验证；dialogue-finalizer 接替完成证据收集、文档、最终检查和本地提交，旧 owner 已停止写入、构建和提交，其原 Android job 改由收尾人核验持久日志。Standards 与 Spec 已分别独立复核。

### 第一批：旁白与场景提示内心约束（已本地提交）

- 本地提交：`044eddefd582e6cd616fbb86c5e8103698609e4f`，提交信息：`强化对话输出约束：旁白不携带内心独白`，父提交 `98679fa`；未 push。
- 团队按规范与需求两条线独立审阅。需求轴通过；规范轴发现装饰名在流式与最终解析之间不一致，已修复。
- 新增 `DialogueSpeakerContract.kt`，两条路径共用名称规范化与场景判定；场景发言强制去掉内心，流式场景 role 统一为 `scene`。测试覆盖场景 speaker、装饰名、正文保留及角色内心保留；同步 `docs/server-api.md`。
- 该批定向 JVM 回归与 `:server:compileAndroidMain` 已通过。完整 `:server:jvmTest` 当时执行 347 项，1 失败、1 跳过：`PluginBuilderServiceTest` 出现 `UncaughtExceptionsBeforeTest`，报告中的抑制异常来自读心测试的派生 worker 在临时目录删除后写回 receipt；该失败类单独 7 项复跑通过。第二批已修正测试清理并重新完成全量回归，见下文。

### 第二批：第 9 节三项优化（随本提交完成）

1. **临时 NPC 提示与白名单一致**：`DialoguePayloadBuilder` 明确以本轮 `input.allowed_responders` 为白名单。未登记 NPC 只能由旁白/场景提示转述，不得自增参与者或承诺后续可用；保留不得虚构主角身份、秘密背景、第二名未登记 NPC 的限制。插件已登记、位于参与者和本轮白名单内的 NPC 仍可发言，运行时白名单没有扩展。
2. **回复条数从提示落到运行时**：`DialogueResponseParser.parse(..., responseLimit)` 要求正数，在未知/禁止 speaker、空白正文及连续 canonical speaker 备选项过滤后，才计算有效响应数。普通回复、流式最终解析和纠错均传入同一 payload 上限。`dialogue`/`narration` 默认 2，`plot`/`fourth_wall` 默认 3；有效 @人物数 N 可抬高到 N，`plot` 至少 N+1；旁白/场景提示各占一条。
3. **删除未使用的纯文本入口**：移除 `parseSingleSpeakerPlainText` 及其专属旧测试；模型主协议仍为 NDJSON，继续兼容 JSON 数组和 `responses` 包装，不启用纯文本兜底。

流式新增 `DialogueStreamResponseLimit`，按白名单过滤后的原始对象 index 计数，字段/分块不重复占名额。首次生成与格式重试分别实例化 parser/limiter；重试的 `reset` 清掉旧增量。达到上限后，已接受对象的后续正文与心声继续输出；无效/重复对象不占预算，原始 index 可以有缺口。`COMMITTING` 恢复、`COMPLETED` 重放和 operation 查询继续使用已保存的响应列表，旧回执即使超过新上限也不会被重新截断，分支复制的旧历史保持原样。

**回归暴露并修复的实际缺陷**

- 第一轮定向测试 56 项中 2 项失败。完整括号 speaker（如 `【旁白】`、`【林 晚】`）此前被当成括号说明整体删除，导致场景对象消失、后续超额对象漏入。共享规范化现保留完整括号中的名字，仍剥离人名后的括号说明；原始预期索引 `[3, 5, 6]` 未改并已通过。
- 纠错分支使用当前 `allowed_responders` 后暴露 state JSON 未解码：`JsonPrimitive.toString()` 给名字带入 JSON 引号，绕过 muted 匹配并污染保存名称。场景进度汇总现先经已有 `jsonMap` 递归解码，纠错继续遵守当前禁言和受控角色限制；原预期 `[沈照, 李斌]` 未改并已通过。
- Spec 复核发现流式首尾空白与最终 `.trim()` 不一致。增量投影现等待潜在尾随空白后再决定是否作为内部空白发送，正文首个非空白字仍无需等待字符串或 JSON 闭合；内心同样先 trim 再截断。保留内部空格/换行，空白正文不投影、不占预算。
- 测试夹具清理改用既有 `DialogueService.deleteSessionData`，先取消并等待派生/Projection worker 再删临时目录；没有修改相应生产清理逻辑。新一轮完整回归未再出现上述后台写回异常。

**验证证据**

下列 Gradle 均在 `kmp/` 下严格串行运行；模型调用仅使用 localhost 假 HTTP/SSE 服务和 `test-key`，没有真实模型请求。

```bash
# 定向回归：exit 0，59s，7 suites / 57 tests / 0 failures / 0 errors / 0 skipped
./gradlew :server:jvmTest \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueResponseParserTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueStreamResponseLimitTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueTemporaryNpcContractTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueReplyInnerThoughtTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.DialogueStreamSpeakerFilterTest' \
  --tests 'top.wkbin.zaomeng.ktor.utils.DialogueStreamParserTest' \
  --tests 'top.wkbin.zaomeng.ktor.services.CorrectionBranchTest' \
  --no-daemon --stacktrace --console=plain

# 完整 JVM/shared：exit 0，5m41s，395 tests / 0 failures / 0 errors / 1 skipped
./gradlew :server:storage:jvmTest :server:llm:jvmTest :server:http:jvmTest :server:jvmTest \
  :app:shared:jvmTest --no-daemon --stacktrace --console=plain
# 服务端 JVM/Android 编译：exit 0，1m5s
./gradlew :server:compileKotlinJvm :server:compileAndroidMain \
  --no-daemon --stacktrace --console=plain

# Android 原任务：持久 daemon 日志证实 BUILD SUCCESSFUL in 1m 54s；外层 job exit code 无法取回
./gradlew :app:androidApp:testDebugUnitTest :app:androidApp:lintDebug :app:androidApp:assembleDebug \
  --no-daemon --stacktrace --console=plain
```

完整 XML 数量：storage 3、llm 22、http 无测试源（`NO-SOURCE`）、server 365、app/shared 5；合计 395，其中 394 项实际通过。唯一跳过是既有 `SillyTavernImportTest.bundled SillyTavern export shapes are accepted`，未设置可选 `SILLYTAVERN_CHECKOUT`。HTTP 集成类 11 项覆盖模式/提及数上限、重试预算重置、当前禁言纠错、旧回执恢复/重放，以及 delta、结果、transcript、receipt 的空白一致性；limiter 8 项覆盖三种协议和 1/9/整段输入分块、合法 index 空洞、空白对象和达到上限后的后续字段。

**Android 原构建与证据边界**

- 原 job 为 `bash-dd7e8b4048e34217`，启动命令如上。最终收尾会话的 `job_list` 不可见该任务，单次 `job_output(..., wait=false)` 返回 `unknown job`；外层退出码与逐任务 stdout 无法取回，不能补写成 exit 0。
- 持久日志 `/root/.gradle/daemon/9.6.1/daemon-8195.out.log` 第 45、54～67 行可核对：2026-12-03 20:04:38 +0800 开始执行，20:06:32 +0800 完成；明确输出 `BUILD SUCCESSFUL in 1m 54s`，451 actionable tasks（164 executed、21 from cache、266 up-to-date），并写入本仓库 Android lint 报告。20:38:57 +0800 检查已无 Java 进程，原构建没有继续占用 Gradle。
- `kmp/app/androidApp/build/reports/lint-results-debug.txt` / `.xml` 的时间为 20:06:23 +0800，文本结论为 **0 errors、1 warning**：现有 `network_security_config.xml` 的 `InsecureBaseConfiguration`（允许明文流量），本轮未修改该配置。
- `kmp/app/androidApp/build/outputs/apk/debug/androidApp-debug.apk` 及 `output-metadata.json` 时间均为 20:06:32 +0800，与日志完成窗口一致；构建成功以 daemon 的明确结论为依据，产物只作为同次构建的交叉证据。
- 当前 `androidApp/src/` 仅有 `main`、`debug` 源文件，没有测试源，构建目录也无该模块的 unit test XML。原命令虽包含 `testDebugUnitTest`，但因逐任务 stdout 不可取回，**未确认实际执行 Android 单测用例**，也不臆写 `NO-SOURCE` 状态；本轮测试执行证据是上述 JVM/shared 回归。
- 收尾人综合原命令记录、持久成功日志、lint 结论与同窗 APK 完成技术签核；证据已足够，不重跑已完成的 Gradle，不扩大验证范围。

两轴独立只读复核均已通过：`spec-reviewer` 的 Spec 结论为 Blocker 0；`standards-backup` 的 Standards 结论为 Blocker 0，需改代码的额外建议 0。收尾人已收到两位转发的既有结论，没有重做或扩展复审；复核者未独立运行 Gradle，构建结果来自执行者证据。接口行为已同步 `docs/server-api.md` §4.3、§4.4、§5.4；最终定向 diff、敏感文件检查及 `git diff --check` 随本提交完成。

**交付边界**

- 本轮优化随本节单独本地提交，提交信息：`统一对话白名单与回复上限并校准流式结果`。确切优化提交哈希从 `git log --oneline 044edde..HEAD` 与最终回执核对。
- 未执行 push，未改写已有历史，未提交密钥、签名、数据库、缓存或构建产物；未调整版本号，未生成 release APK。
- 尚未在真实设备执行本次旁白内心过滤/流式 UI 冒烟，未用真实模型 Key 验证；这些限制继续保留。第 9 节三项优化完成后无需再次实现，后续按用户新的指示处理。

---

## 11. 客户端增量展示验收（2026-12-03）

> 本节补充第 10 节之后的客户端工作，不重开已完成的后端优化。接手基线与修改前 HEAD 均为 `ab42d8cbad0bf82fac9ff6c50e276c3eca4572c9`。用户授权继续推进验收并独立本地提交，lead 负责沟通，dialogue-finalizer 完成技术执行；未授权 push、安装或交付新安装包。

**范围与最小修复**

- 新增 `kmp/feature/dialogue/src/jvmTest/.../ChatStreamUiBehaviorTest.kt`，从 Repository 的事件输入调用真实 `ChatStreamEngine.start(...)`，断言可观察的 `ChatUiState`；没有通过读取私有缓冲区验证实现。
- 该边界下先发 `inner_thought`、再发首个可见 `message` 时，旧逻辑已将即时 flush 额度用于心声，正文会等到后续合批。`ReplyDeltaBuffer` 现独立记录首个非空白 `message`，让它立即 flush，并在 reset 时复位。保留首个任意 delta 即时和后续既有 **40ms** 合批；没有增加打字延时、平台 API 或 EOF 缓冲。生产改动仅 `ChatStreamEngine.kt` 的 6 行新增、1 行删除。
- 依据是根 `AGENTS.md:67–68` 与 `docs/adr/0002-ndjson-dialogue-streaming.md:14` 的首个可见正文即时要求。`docs/server-api.md:480,499` 的 SSE 契约没有承诺跨字段 `message` 必先于 `inner_thought`，因此该防御性修复落实已有客户端要求，没有变更 API，无需修改接口文档。
- **可达性边界**：当前内嵌 `DialogueStreamParser.feed` 在每个对象内先处理非空 `message`、再处理 `inner_thought`，SSE 消费保持事件顺序。因此心声先到是合成的客户端契约边界输入，不能宣称已经从当前内嵌 producer 或真实设备端到端复现。

**已执行的 3 项行为用例**

1. `first message is visible immediately even when inner thought arrives first`：先显示心声，再收到正文“你”，不推进虚拟时间即可观察到正文，且仍在 sending 状态。
2. `reset discards queued content and immediately displays the retry first message`：reset 清掉旧增量与待合批心声，重试首正文在虚拟时间 0 可见；推进调度器后旧内容不再出现。
3. `lightweight completion preserves narration and history without duplicate or delayed replies`：保留 `scene` role 和有缺口的 index（3、5），角色心声不串入旁白；轻量 complete 合并旧历史与本轮条目，清掉 streaming/pending/sending，重复 complete 不重复追加，延后 flush 不重新带回旧流式状态。

这些用例证明事件输入到 UI 状态输出，不证明实际 Compose 渲染、原始 SSE 解码、服务端旁白心声过滤或真实模型行为。另作静态核对：`TranscriptBubble` 的普通 scene 分支提前返回，阅读布局显式排除 scene 心声；未发现需修改的 UI 分支，未增加 UI 生产改动。

**真实红绿与本轮验证**

下列命令均从 `kmp/` 串行运行，没有重新跑已完成的后端回归。

```bash
# 同一首正文用例：修复前编译成功后断言失败，修复后原断言通过
./gradlew :feature:dialogue:jvmTest \
  --tests 'top.wkbin.zaomeng.feature.chat.ChatStreamUiBehaviorTest' \
  --no-daemon --stacktrace --console=plain
# red: bash-76f1fb0a2c1c43ab，exit 1，1 test / 1 failure；expected:<[你]> but was:<[]>
# 首次 green: bash-4df4032f5f8b4ca4，exit 0，25s
# 当前 3 用例 green: bash-e421085225db4813，exit 0，14s，3 tests / 0 failures / 0 errors / 0 skipped

# 完整对话模块 JVM 回归 + Android 对话模块编译
./gradlew :feature:dialogue:jvmTest :feature:dialogue:compileAndroidMain \
  --no-daemon --stacktrace --console=plain
# bash-81c5713cdfaa4b7b，exit 0，BUILD SUCCESSFUL in 33s
# XML: 17 suites / 67 tests / 0 failures / 0 errors / 0 skipped；compileAndroidMain 实际执行

# 按根 AGENTS 完成标准补应用集成验证，不作为版本发布或安装包交付
./gradlew :app:androidApp:assembleDebug --no-daemon --stacktrace --console=plain
# bash-45345517727545e2，exit 0，BUILD SUCCESSFUL in 22s
# 275 actionable tasks: 23 executed, 252 up-to-date
```

本次 assemble 的 `mergeLibDexDebug`、`packageDebug`、`assembleDebug` 实际执行；资源合并、manifest 和 `validateSigningDebug` 等保持 up-to-date，不能写成重新全量执行。没有再次执行 Android lint 或声称运行了 Android 单测。保留既有 Gradle 实验选项/未启用部分模块 host test/deprecation 警告，以及 `ChatViewModel.kt:773` 的非空对象安全调用警告；本轮未改这些配置。

**独立审查与交付边界**

- lead 派发 fresh 两轴，只读本轮固定 `git diff ab42d8c -- <本轮路径>` 并另读未跟踪测试全文。Spec 的 `client-spec-reviewer`：Blocker 0，missing/extra/wrong 均 0，建议保留首正文修复。Standards 的 `client-standards-reviewer`：硬违规 0、阻塞 0、smell 0；非阻塞建议 1，后续可加空/纯空白首 message 的 0 虚拟时间用例，静态逻辑已正确，本轮按 lead 指示不扩大。两位均未运行 Gradle，执行证据来自 finalizer；Standards 已收到本轮 assemble 成功补证。
- 本轮最近适用规范是根 `AGENTS.md` 与 ADR-0002，目标目录没有更近的 AGENTS。源码/测试在两轴审查及最终构建间保持冻结；最终文档、`git diff --check`、敏感路径检查和精确 stage 随本次独立本地提交完成。确切提交哈希从 `git log --oneline ab42d8c..HEAD` 与最终回执核对。
- `standards-backup` 的只读真机前提检查实际调用应用列表，返回“手机操控已在 DSH 设置里关闭。请用户在 设置 → 手机操控 里打开后重启引擎。”因此未安装、打开或操作造梦应用，没有设备版本、旁白显示或真实流式 UI 冒烟结果，也没有通过其他通道绕过该关闭状态。
- 未读取或输出模型密钥，未发真实模型请求；本轮也未取得应用当前模型配置的可核实状态，不能将未验证误写成“没有 Key”或“模型未配置”。设备控制可用及模型调用前提具备后，仍需真实设备/真实模型验收。
- 本轮只提交客户端生产文件、对应 JVM 测试和本文 3 个文件；未调整版本号或签名、未修改后端或协议，未纳入密钥、数据库、缓存或构建产物，未 push。验证生成的本地 debug APK 不作交付，不执行安装。

