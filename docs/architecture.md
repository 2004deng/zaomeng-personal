# 系统架构

本文档描述造梦个人版的 Android/KMP 主实现。交付物为 Android APK；JVM 目标用于回归测试。旧 Python/Web 与桌面、iOS 入口已移除。其他说明见[文档导航](README.md)。

## 总览

造梦是本地优先应用：Compose Multiplatform 客户端与内嵌 Ktor 服务运行在同一设备，数据保存在 Room/SQLite 中；只有模型请求、在线书库和显式下载等功能访问外部网络。

```mermaid
flowchart LR
    UI["Compose UI"] --> VM["ViewModel"]
    VM --> Repo["Application Repository"]
    Repo --> LocalHTTP["data:remote / localhost HTTP / SSE"]
    LocalHTTP --> Routes["Ktor Routes"]
    Routes --> Services["Domain Services"]
    Services --> Storage["StorageService"]
    Storage --> Docs["Room Document Store"]
    Storage --> Domain["Room Domain Tables"]
    Services --> Prompt["PromptLoader"]
    Services --> LLM["LlmClient"]
    LLM --> Provider["OpenAI-compatible Provider"]
    Services --> Plugins["Plugin Host"]
```

## 模块职责

| 模块 | 职责 |
| --- | --- |
| `app/shared` | 共享 UI、导航、ViewModel、展示层 DI 与应用级偏好 |
| `core/contracts` | 跨层 DTO、稳定契约和纯值类型 |
| `core/domain` | 用例与依赖倒置的 Gateway 契约 |
| `core/runtime` | 嵌入式后端、端点与安全存储等运行时抽象 |
| `data/remote` | Ktor API client、SSE、在线书库下载、流式文件读写和偏好存储 |
| `data/repository` | 应用 Repository 实现与 domain Gateway 适配 |
| `ui/shared` | 主题、跨平台 UI 辅助、平台能力 actual 与共享展示模型 |
| `feature/books` | 书卷域 Screen/ViewModel：书架、在线书库、导入、继续蒸馏、原文知识、书卷详情 |
| `feature/dialogue` | 对话域：聊天流式交互与会话列表/分页 |
| `feature/persona` | 人物域：人物档案、人物关系、可复用卡片 |
| `feature/settings` | 设置域：模型与应用设置、插件工坊 |
| `feature/studio` | 创作域：章节、剧情回顾、时间线、跨作品共演 |
| `app/androidApp` | Android 入口、权限、签名与 APK 打包 |
| `server` | 本地 Ktor 聚合模块：路由、业务服务、插件宿主与平台入口，组合 storage/llm/http |
| `server/storage` | Room、StorageService、PathSafety 与领域模型 |
| `server/llm` | LlmClient、模型密钥、提示词构建与响应解析 |
| `server/http` | HTTP 插件、SSE 编码器与基础路由 |
| `plugins-api` | 插件稳定契约 |
| `builtin-plugins` | 官方内置插件 |

共享业务尽量位于 `commonMain`。系统 API、HTTP engine、日志、数据库 builder、ZIP 和平台安全存储等能力通过平台接口隔离。

## 本地请求路径

1. UI 将用户事件交给 ViewModel。
2. ViewModel 生成 operation ID，通过 Repository 请求本地 Ktor。
3. Route 校验 run/session 参数，调用业务 service。
4. Service 读取有界会话上下文、人物资料、世界状态、记忆和原文检索片段。
5. `PromptBuilder` 生成模型消息，`LlmClient` 请求外部 provider。
6. 模型 SSE 被平台 HTTP 实现逐行读取，结构化 delta 由服务端投影为可见对话事件。
7. Route flush 本地 SSE；Repository 解码事件；ViewModel 幂等合并到 UI。
8. 最终结构校验成功后提交 turn 和 session manifest，派生记忆/状态可在后台合并执行。

## 对话流式协议

模型侧多角色协议采用 NDJSON：

```jsonl
{"speaker":"角色甲","message":"第一句。"}
{"speaker":"旁白","message":"门外风声渐紧。"}
```

服务端不等待整份响应结束。当当前行的 `speaker` 已完整且 `message` 开始到达时，增量投影器即可发出可见文字。最终提交仍要求至少存在一条通过 speaker 白名单和字段校验的完整响应。

对外本地 SSE 区分：

- `status`：生成阶段提示；
- `delta`：角色台词、场景或推理增量；
- `reset`：结构失败后重试，客户端清除上一版临时输出；
- `complete`：提交成功，携带轻量 session 和本轮 transcript 增量；
- `failure`：失败信息及可重试标志。

## 蒸馏生命周期与阶段恢复

`DistillExecutor` 在同一书卷生命周期锁内注册任务，停止接口写入 `control.stop_requested=true` 并取消协程；任务仍保持 `status=running`、`progress.stage=stopping`。完成回调在子请求退出后写入 `stopped` 并释放任务槽，重蒸馏、恢复和删除复用该生命周期边界。模型降级、关系生成和可选质量检查继续传播协程取消。

每个人物落盘后立即记录 `completed_characters` 并刷新索引，再执行可选质量检查。失败人物与错误分别保存在 `failed_characters`、`character_errors`；成功重试只清理对应人物的错误。收尾从持久检查点计算总数和完成数，保留其他人物、产物索引及质量元数据。`ready` 表示仍有可使用资料，不代表所有阶段成功；部分失败的 `success=false`、`progress.stage=partial`。

关系图以独立 `graph_status` 和 `graph_error` 记录，可通过 `retry-relations` 单独执行；不重写人物档案或清空人物失败状态。恢复发现人物全部完成而关系图未完成时只执行关系阶段。进程重启会把失去内存任务的运行清单标为可恢复中断，运行中的关系阶段变成 `stopped`。

## 聊天失败发送暂存

`AppPreferencesRepository` 通过 DataStore 按 run/session 保存一条已尝试发送的 `PendingChatSend`。客户端在网络请求前持久化输入、operation ID、原请求开关和历史基线；未发送的普通输入另走会话草稿，见下一节。暂存不可被另一次操作静默覆盖，成功或用户明确编辑/删除时只移除匹配 operation 的记录，删除会话/书卷时清理其暂存。

打开会话后恢复失败气泡并查询原 operation 回执，不自动生成。结果未知时禁用重发和删除；确认失败后允许重发、编辑、删除；确认已提交时恢复该 operation 的结果并移除暂存。持有暂存时不以其他轮次的历史增长推断本次成功。流在没有 `complete` 的情况下结束也进入结果核对流程，不把 EOF 当成成功。

## 聊天停止与草稿

普通发送在请求真正开始前就把 `sending` 置位，输入框只由 `ChatUiState.canEditDraft` 控制，因此生成期间可以继续编辑下一条，而发送、工具与会话切换仍按原条件禁用。发送开始时先清空输入并暂停草稿写入，`savePendingChatSend` 在同一 DataStore 事务里写入 outbox 并删除被消费的草稿，随后恢复草稿写入，避免崩溃后重复恢复已发送内容。

停止按钮调用 `ChatViewModel.stopGeneration()`：取消当前流式协程，立即把本轮标记为结果未知并进入 `reconcileUnknownSend()`。回执为 `completed` 时合入该 operation 的提交结果；为 `failed` 时保留为可重试的失败消息；仍在生成时保留核对/恢复入口。若停止发生在 outbox 落盘前，会补写这次发送，保证消息不丢。

输入内容、输入模式、回复节奏与人物代发按 run/session 防抖保存到 `chat_composer_draft/…`（350 ms），首次打开或切换会话时恢复，刷新同一会话不覆盖当前输入。编辑失败消息时把失败内容放回输入框，并保留下一条草稿。草稿为默认值时不写盘，`forgetSession`/`forgetRun` 同时清理。

聊天状态编排按职责拆分：`ChatViewModel` 保留会话加载、输入与对外入口；`ChatModelController` 管理渠道/模型面板，`ChatSceneImageController` 管理场景图和每轮配图，`ChatRecoveryController` 管理发送结果核对。这些控制器通过同一个 `ChatUiState` 更新回调协作，修改时可分别补回归测试。

## 模型参数与上游兼容

模型档案的 DTO 位于 `core/contracts`，持久化模型位于 `server/storage`；保存、连接测试和能力检测由 `SettingsManagementService` 编排，`ModelProfileEditorViewModel` 传递编辑中的相同参数。模型 Key 继续走安全存储，不进入档案响应。

模型能力判断集中在 [`ModelCapabilityRegistry`](../kmp/core/contracts/src/commonMain/kotlin/top/wkbin/zaomeng/data/api/ModelCapabilities.kt)：思考档位、固定温度、`enable_thinking`、默认 token 参数、原生 JSON 和 stream usage 支持统一从这里解析，设置界面、请求构造和能力探测只消费结果。新增或调整模型时优先修改该注册表与内置目录，不要在调用方按模型名散落判断。

`LlmClient` 的非流式、callback/Flow 流式、连接测试和能力探测共用请求构造。档案温度可选，显式设置时覆盖任务温度，留空沿用任务默认；输出预算取任务预算与档案上限的较小值。Token 参数和单对象 JSON 模式保留服务商自动规则，也可由用户覆盖。NDJSON 不属于单个 JSON 对象，聊天及 NDJSON 探测不会发送 `response_format=json_object`。

连接测试检查兼容响应结构，能力探测仅替换正在测试的能力参数，不保存设置。模型侧 `ModelSseReader` 按帧合并多行 `data:`，`consumeModelSse` 统一处理上游错误、DONE、用量与增量；它与本地客户端接收的 `status/delta/reset/complete/failure` 是不同协议层。上游错误及时终止，不被当成成功空回复；孤立坏帧可以跳过，下游异常与取消直接传播，首个完整事件不等待 EOF。

协议限制和参数范围见[模型设置契约](server-api.md#9-模型设置)。档案请求超时目前只用于非流式请求；原生 Anthropic 协议和 tool/function calling 未实现。

## 提示词与上下文

`DialoguePayloadBuilder` 汇总运行状态，`DialoguePromptBuilder` 负责压缩和分区。上下文主要包括：

- 近期 transcript；
- 参与角色资料和关系；
- scene progress 与世界事实；
- 用户管理的记忆和长期记忆；
- 当前输入及插件增强；
- 原作动态检索出的少量证据。

提示词源位于 [prompts/](../prompts/)，随 APK 打包的资源有两处：

- [共享 Compose 资源](../kmp/app/shared/src/commonMain/composeResources/files/prompts/)；
- [Android 服务端 assets](../kmp/server/src/androidMain/assets/)。

维护时按相同相对路径同步源文件与两处内置副本。Android 的 `AndroidPromptSource` 优先读取 assets；修改源目录后需同步资源并重新打包才能在默认 APK 运行环境中生效。详细加载方式与验证命令见[提示词维护说明](../prompts/README.md)。

## 对话描写与读心视角

对话描写规则集中在 `turn_system.yaml` 的 `small_action_rule`、`description_rule`、`external_perspective_rule`、`inner_perspective_rule` 与 `inner_thought_rule.yaml`，由 `DialoguePromptBuilder` 按读心开关装配：关闭时注入外部观察规则，开启时注入有限视角规则并附 `inner_thought` 字段约定；`DialoguePromptRules.userAgencyRule` 把禁止发言名单扩展为“不得代写用户一侧的台词、动作、感受与决定”，NPC 的意图与尝试不等于用户已接受。`responseStyleRule` 与 `DialoguePayloadBuilder` 的输出契约要求同一角色的连续台词、动作与允许的心理写在一个 `message` 内，用 JSON 转义的换行自然分段——连续同名 NDJSON 对象会被解析器去重，因此拆分描写不能靠新增同名对象。气泡渲染根据引号（含中文引号、直角引号和英文双引号）、`*…*` 与括号区分台词和叙述；整段没有这些标记时，自然叙述与台词不会自动区分，所以 `small_action_rule` 要求叙述与台词混写时台词用中文引号“”，只有台词时可不加。“旁白”输入下，`responseStyleRule` 与 `response_count_rule`、`output_rule` 一致，要求先从用户旁白结束处接一条场景级旁白，再写人物反应。

读心关闭具有隐私语义，不只是隐藏展示。是否开启以会话的 inner-thoughts 增强器状态为准（`DialogueService.isInnerThoughtsEnhancerActive`），主回复另接受请求中的 `include_inner_thoughts`。关闭时，主回复（流式与非流式）在提交前丢弃模型仍输出的 `inner_thought`，流式也不发送该字段的增量；主回复、重新生成/修正版、剧情导演与联想的 `latest_exchange`、深度复核的历史以及会话摘要的生成输入都不含历史 `inner_thought`；头像情绪徽标不读取隐藏内心。重新生成与修正版（`DialogueAdvancedService.correctLatest`）按同一会话状态生成：开启时注入有限视角规则与 `inner_thought` 输出约定，关闭时修正上下文的 `original_responses` 与新写入的修正回复都不含内心；新分支复制的旧历史仍保留原有 `inner_thought`。续写建议代写的是用户一侧的下一句，无论开关都剥离历史条目的 `inner_thought`。小说改写按设计保留内心。剥离用的公共函数在 `InnerThoughtVisibility.kt`。

读心开启时 `inner_thought` 仍为第一人称短独白。`InnerThoughtLimit.truncate` 是唯一的 50 个 UTF-16 code units 上限，流式投影与最终解析共用：取前 50 个单元后，若末尾为高代理项就再少取一个，因此截断结果不会以孤立高代理项结尾；截断不按字素簇切分，组合表情仍可能被截开。最终解析先 `trim()` 再截断，流式投影不 `trim()`，有首尾空白时两者的文本仍可能不同。流式增量另由 `DialogueStreamParser.processField` 默认按 24 个 UTF-16 code units 切成多个事件（既有行为，`message` 同样如此），跨切分点的代理对可能落进相邻两个事件，生成中可能短暂显示替换字符；完成后客户端清空临时流式内容，改用提交结果。正文心理不产生新客观事实，读者可见的内心不会自动成为其他角色的知情内容；人物知识边界继续由 `knowledge_boundary_rule` 与既有投影约束。

剩余限制：会话摘要按卷的 seq 范围与 `sourceHash` 复用，开启读心期间已生成的摘要卷在关闭后不会重算，仍可能间接带有当时的内心信息；关闭前已存入 transcript 的内心字段继续保存在历史中，只是不再展示，生成上下文按上述路径剥离字段。续写建议只剥离历史条目的内心，`memory_context` 中的会话摘要仍会传给模型；读心开启时生成摘要的输入含内心，摘要可能将这些信息间接带入续写建议。描写、视角、用户控制权、台词引号与“旁白先接场景旁白”都是提示词约束，模型仍可能违反。

## 用户事实纠正

聊天消息的“纠正事实”把来源引用、正确事实、作用范围与所选替代条目记录在书卷的 `fact_corrections.json`。它是 Room 文档存储中的单独业务文档，经过 `StorageService` 路径锁原子更新；没有新增领域表或数据库版本迁移。旧存档没有该文件时行为保持兼容。

生成时读取适用于当前会话的生效记录，在普通/角色卡聊天、代写、联想、导演和复核消息末尾加入独立系统规则，明确用户纠正优先于历史、人物资料、原文及自动记忆，且不授予角色额外知情权。固定/自动记忆只按来源会话及被选 ID 排除，世界事实及同源知识账本按选择投影排除；原数据不被破坏性重写。

`session` 范围隔离当前分支，`run` 范围适用于本书全部会话。新分支只复制来源轮次仍被保留的分支纠错，副本独立撤销。保存以 operation ID 幂等，撤销只改变记录状态，不把旧快照覆盖到之后的用户修改。世界事实与时间线接口根据可选会话参数展示纠错结果及来源标记。

完整书卷包携带纠错文档，导入时重映射书卷 ID；不携带会话的导出同时排除纠错文档。所有记录上限与选择上限明确拒绝超限，不自动丢弃用户事实。接口见[事实纠正契约](server-api.md#55-用户事实纠正)。

## 原文检索

小说全文和 `original_knowledge.json` 是本地证据库，不会整份发送给模型。系统在本地建立/缓存可检索结构，每轮根据用户输入、角色和场景检索少量条目；PromptBuilder 再限制条目数量和单条长度。

该设计把原文 IO/索引成本与模型 token 成本分离：读取本地文件不消耗模型 token，只有注入提示词的摘录消耗 token。

## 持久化

`StorageService` 提供统一路径与原子读写语义。生产环境由两类 Room 数据共同支撑：

- `documents`：按路径保存 JSON、Markdown、原文、资源等业务文档；
- 领域表：runs、sessions、messages、cards、personas 等，用于索引、列表和分页。

`DomainStore` 在已识别文档写入/删除时同步领域表。任何新增文档类型都要评估是否需要同步规则。

`DocumentStore` / `DomainStore` 当前保留同步接口，通过 `runBlockingPlatform` 等待 Room DAO；
Room 的查询上下文在 IO 上执行，但调用线程仍然阻塞，调用方必须在 `platformIoDispatcher` 上运行。
HTTP 入口在鉴权之后通过 `configureStorageDispatch` 统一包裹 API 调用链，健康检查保留在请求调度器上；
`withContext` 保持结构化取消与异常传播，不创建独立后台请求。`respondBytesWriter` 的写出协程同样在
该 IO 上下文执行，SSE 仍按事件及时 flush，不缓存到响应结束。回归测试在单线程请求调度器下覆盖
存储阻塞、健康检查和 SSE 首帧，并以 Ktor `developmentMode` 的两种取值各跑一遍；这些 pipeline 由
测试自行装配（手动调用 `configureStorageDispatch`），并不启动 `LocalBackendController` 的完整生产装配。
请求超时用例在测试内安装 `withTimeout` 插件模拟服务端超时，只证明超时能传播到 IO 处理协程并结束它；
生产装配目前未安装 `RequestTimeout`，取消依赖引擎与客户端超时。该检查不把客户端关闭响应等同于
服务端取消，也不声称同步 Room 桥接本身可被立即中断。
文档目录查询使用 `path >= prefix AND path < prefixEnd` 的半开区间，其中下界为 `目录路径 + "/"`、
上界为 `目录路径 + "0"`，直接使用现有 BINARY 主键索引；不依赖 SQLite 的 `LIKE` 大小写语义，
目录名中的 `%`、`_`、`!` 均按普通字符处理。列举、存在性检查、重命名及递归删除共用这一边界，
不会把仅大小写不同或名称具有相同前缀的兄弟目录当作子目录。本次未改变 schema，不需要数据库迁移。

### 本机偏好与输入暂存

聊天展示偏好、已尝试发送的 `PendingChatSend` 和会话输入草稿不进入书卷文档，而是保存在设备级 DataStore：
`pending_chat_send/…` 与 `chat_composer_draft/…` 都以 `run长度:run/session` 为键，互不覆盖。草稿只在本机，
不随书卷包导出；卸载应用或清除数据后连同其他偏好一起丢失。删除会话或书卷时对应键一并清理。

### 会话历史

session manifest 只保留近期 transcript。当条目超过阈值时，旧条目成批移动到 archive 文档，manifest 保存 `transcript_start` 和 `transcript_count`。生成路径读取轻量 manifest；详情和分页路径按需物化完整历史。

### 大型资源

重新蒸馏上传的原文使用内容摘要去重。旧 Web 导出中自带的 Mermaid runtime 不属于关系数据，导入 KMP 时可以丢弃。运行时关系图使用结构化关系资料，而不是为每个 run 保存一份 JS runtime。

## 并发与幂等

- operation ID/turn ID 标识一次用户发送，用于断线恢复和重复请求判断。
- 同一 session 的 manifest 提交受会话级互斥保护。
- 后台状态、世界记忆和长期记忆任务按 session 合并，不能覆盖更新后的前台提交。
- 客户端按 turn ID 合并 complete 增量，避免断线重放造成历史重复。

## 安全边界

- Android 的模型 API key 经 `ModelApiKeyService` 和平台安全存储访问，使用 Android Keystore 加密，不进入 Room 业务文档或导出包。
- JVM 中保留的平台实现用于回归测试；发布产物仅为 Android APK。
- ZIP、插件、模型响应、用户文本和路径参数全部视为不可信输入。
- 本地服务只为应用提供接口，不应暴露为公共网络服务。
- 诊断日志只记录截断文本和阶段指标，避免泄露完整原文、对话或密钥。

## 相关决策

- [ADR-0001：本地内嵌 KMP 后端](adr/0001-local-embedded-kmp-backend.md)
- [ADR-0002：多角色对话采用 NDJSON 流式协议](adr/0002-ndjson-dialogue-streaming.md)
- [ADR-0003：会话 transcript 有界清单与分块归档](adr/0003-bounded-transcript-archive.md)
- [ADR-0004：原文使用本地检索摘录](adr/0004-retrieved-source-excerpts.md)
