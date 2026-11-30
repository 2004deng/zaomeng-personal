# 提示词维护说明

本目录是造梦 Android/KMP 项目的可审阅提示词源目录。Kotlin 的 `PromptLoader` 已用于运行时加载；文件按用途分为 YAML 配置与 Markdown 整篇提示词。开发约束见[提示词规则](AGENTS.md)，项目入口见[根目录说明](../README.md)。

## 按用途查找

| 目录 | 内容 |
| --- | --- |
| [dialogue/](dialogue/) | 多角色对话、导演、建议、一致性审校、读心、历史检索和会话投影 |
| [chapters/](chapters/) | 章节改写和问书卷 |
| [review/](review/) | 人物补全、字段建议、场景卡和角色卡生成 |
| [distill/](distill/) | 人物蒸馏、关系、输出结构、校验与资料修复 |

YAML 保存可组合的规则、输出约束和带占位符的模板；Markdown 保存完整提示词，由 `loadRawPrompt` 按相对路径读取。蒸馏 Markdown 已位于 [distill/](distill/)，维护时直接使用本目录。

## 源文件与打包副本

相同提示词有三个维护位置，以本目录为可审阅源：

| 位置 | 作用 |
| --- | --- |
| [仓库根 prompts/](./) | 编辑、审阅及 JVM 开发/测试读取 |
| [共享 Compose 资源](../kmp/app/shared/src/commonMain/composeResources/files/prompts/) | 共享资源读取与资源回归测试 |
| [Android 服务端 assets](../kmp/server/src/androidMain/assets/) | Android 内嵌服务的默认提示词资源 |

修改时保持三个位置的相对路径和内容一致。例如修改 [director.yaml](dialogue/director.yaml) 时，两处内置副本都使用相同的相对路径。

## 实际加载方式

- Android 的 [AndroidPromptSource](../kmp/server/src/androidMain/kotlin/top/wkbin/zaomeng/platform/AndroidPromptSource.kt) 优先读取 APK assets，文件系统路径作为回退。修改内置资源后需要重新构建并安装 APK。
- JVM 回归测试的 [JvmPromptSource](../kmp/server/src/jvmMain/kotlin/top/wkbin/zaomeng/platform/JvmServerPlatform.kt) 优先读取仓库根提示词，随后回退到 classpath 中的 Compose 资源。
- [ResPromptSource](../kmp/app/shared/src/commonMain/kotlin/top/wkbin/zaomeng/app/shared/ResPromptSource.kt) 可通过 `ZAOMENG_PROMPTS_DIR` 读取指定目录；该变量仅作用于使用此实现的开发运行环境。

目录中的 [loader.py](loader.py) 与 [__init__.py](__init__.py) 是保留的 Python 辅助加载文件。Android APK 的构建和运行使用 Kotlin 实现。

## 修改与验证

1. 在源目录修改 YAML 或 Markdown，并同步两处打包副本。
2. 保持调用方需要的配置键、占位符、字段类型及必填字段；调整模板时检查 [PromptLoader](../kmp/server/llm/src/commonMain/kotlin/top/wkbin/zaomeng/ktor/services/PromptLoader.kt) 的读取与替换逻辑。
3. 多角色对话输出使用 NDJSON，每行一个含 `speaker`、`message` 的对象，可选 `inner_thought`；保持提示词与调用方的输出约束一致。
4. 比较三个位置的对应文件内容；输出协议变化时补充解析器或 prompt builder 的相关回归测试。

从 [KMP 工程目录](../kmp/) 运行相关测试：

```bash
./gradlew :server:llm:jvmTest :server:jvmTest :app:shared:jvmTest \
  --no-daemon --stacktrace --console=plain
```

要检查提示词在 APK 中的实际效果，还需按[构建与发布](../docs/build-and-release.md)重新打包、安装并验证相关功能。
