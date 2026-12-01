# 文档导航

本仓库维护造梦个人版 Android APK 与 KMP 共享实现。先阅读当前开发入口，再按需求查阅决策、设计和历史资料。历史审查与旧版本回归记录需结合当前源码和验证结果使用。

## 当前开发入口

| 内容 | 文档 |
| --- | --- |
| 项目定位、主要功能与目录入口 | [项目说明](../README.md) |
| 业务模块、依赖配置与测试命令 | [KMP 工程说明](../kmp/README.md) |
| 模块职责、本地请求链路、流式协议与存储 | [系统架构](architecture.md) |
| 当前 Ktor HTTP/SSE 接口、模型设置与插件契约 | [服务端接口](server-api.md) |
| 模型参数覆盖、连接测试、SSE 上游错误兼容 | [模型兼容说明](../README.md#模型兼容与参数覆盖)、[接口规则](server-api.md#9-模型设置) |
| 蒸馏停止、关系图单独重试、部分失败恢复与聊天失败保留 | [用户入口](../README.md#蒸馏停止与失败恢复)、[恢复机制](architecture.md#蒸馏生命周期与阶段恢复)、[聊天失败暂存](architecture.md#聊天失败发送暂存) |
| 普通聊天停止、生成期间编辑下一条与会话草稿 | [用户入口](../README.md#普通聊天停止与草稿)、[实现机制](architecture.md#聊天停止与草稿) |
| 对话描写细节、读心视角与用户控制权 | [用户入口](../README.md#对话描写细节)、[实现机制](architecture.md#对话描写与读心视角) |
| 对话事实纠错、范围、来源与撤销 | [用户入口](../README.md#对话事实纠错)、[实现机制](architecture.md#用户事实纠正)、[接口契约](server-api.md#55-用户事实纠正) |
| 环境、签名、版本号、CI 发布和覆盖安装 | [构建与发布](build-and-release.md) |
| 提示词源目录、打包副本与修改验证 | [提示词维护说明](../prompts/README.md) |
| 开发规则与安全要求 | [协作规范](../AGENTS.md)、[安全政策](../SECURITY.md) |

## 决策与设计记录

状态按文档自身标注列出。提议和草案应结合源码核对实现进度；涉及旧平台的背景按历史记录阅读。

| 文档 | 状态与用途 |
| --- | --- |
| [ADR-0001：本地内嵌 KMP 后端](adr/0001-local-embedded-kmp-backend.md) | 已采纳；本地后端决策，平台范围以当前架构为准 |
| [ADR-0002：NDJSON 流式对话](adr/0002-ndjson-dialogue-streaming.md) | 已采纳；多角色输出协议 |
| [ADR-0003：有界清单与分块归档](adr/0003-bounded-transcript-archive.md) | 已采纳；会话历史与分页边界 |
| [ADR-0004：原文检索摘录](adr/0004-retrieved-source-excerpts.md) | 已采纳；本地检索与提示词预算 |
| [ADR-0005：羁绊仲裁](adr/0005-bond-arbiter.md) | 提议 / 待评审 |
| [羁绊仲裁设计](design/bond-arbiter.md) | 草案 / 待评审；方案细节 |
| [ADR-0006：数字人直播范围](adr/0006-digital-human-livestream-scope.md) | 提议 / 搁置 / 待产品决策；暂不纳入构建 |
| [KMP 模块迁移记录](module-migration.md) | 模块演进与分层背景；当前模块以构建配置为准 |

## 兼容与历史资料

| 文档 | 适用范围 |
| --- | --- |
| [旧数据字典](data-dictionary.md) | 旧 Python/Web 数据及书卷包兼容参考；当前字段以现行序列化模型与实现为准 |
| [旧运行约定](runtime-contract.md) | 2026-05-20 的 Python/Web 与 skill 入口记录，相关入口已移除 |
| [全局代码审查](CODE_REVIEW_GLOBAL.md) | 2026-11-18 的全仓快照，含旧平台；问题状态需重新核对 |
| [服务端代码审查](code-review-kmp-server-2026-11-18.md) | 2026-11-18 的服务端批次快照；问题状态需重新核对 |
| [旧发布回归记录](release-regression-signoff.json) | `v2026.05.16` 于 2026-05-20 的 Windows/WSL/Linux/Termux 签收记录 |

旧发布回归记录保留当时的版本、平台和结果；当前 Android APK 的签收应以对应版本实际执行的验证为依据。

## 目录约定

- [adr/](adr/)：架构与范围决策，标明状态及背景。
- [design/](design/)：功能设计和待评审方案。
- [assets/](assets/)与[images/](images/)：现有文档图片与素材。

新增或调整接口时同步更新[服务端接口](server-api.md)；调整签名、版本和发布流程时同步更新[构建与发布](build-and-release.md)。新增文档在本导航中标明用途和适用范围。
