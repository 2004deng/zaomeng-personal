# 造梦 Android 客户端（APK 自用版）

Compose Multiplatform 写成的 Android 应用，内嵌 Ktor + Room 后端，全部数据保存在本机，
无需部署服务器。桌面与 iOS 入口已从本仓库移除，只保留 APK 构建。

## 模块

```
kmp/
├── app/androidApp/     # Android 入口，产出 APK
├── app/shared/         # 导航、App、ViewModel/DI 装配与共享 Compose UI
├── core/{contracts,domain,runtime}
├── data/{remote,repository}
├── feature/books/      # 书卷：书架、在线书库、导入、继续蒸馏、原文、详情
├── feature/dialogue/   # 对话：聊天、会话列表
├── feature/persona/    # 人物：档案、关系、卡片
├── feature/settings/   # 设置：模型/应用设置、插件工坊
├── feature/studio/     # 创作：章节、剧情回顾、时间线、共演
├── ui/shared/          # 主题与跨平台 UI 辅助
├── server/             # 内嵌 Ktor：路由 / 服务 / 插件（含 storage、llm、http 子模块）
├── plugins-api/、builtin-plugins/
```

JVM 目标保留下来供 `jvmTest` 回归测试使用，不产出桌面分发包。模块列表以 [settings.gradle.kts](settings.gradle.kts) 为准，依赖版本统一维护在 [libs.versions.toml](gradle/libs.versions.toml)。

## 开发入口

- [系统架构](../docs/architecture.md)：模块职责、本地请求链路与流式协议。
- [服务端接口](../docs/server-api.md)：当前 HTTP/SSE 契约；[旧数据字典](../docs/data-dictionary.md)用于历史书卷包兼容参考。
- [构建与发布](../docs/build-and-release.md)：环境、签名、版本号和 GitHub Actions。
- [文档导航](../docs/README.md)：设计决策、历史审查与迁移记录。

## 构建

需要 JDK 21 与 Android SDK（compileSdk 37 / targetSdk 36 / minSdk 24）。

```bash
# 从本目录运行；先按「构建与发布」文档准备 SDK 和签名
./gradlew :app:androidApp:assembleRelease
./gradlew :app:androidApp:assembleDebug

# 检查
./gradlew :app:androidApp:testDebugUnitTest :app:androidApp:lintDebug
./gradlew jvmTest
```

APK 输出在 `app/androidApp/build/outputs/apk/{release,debug}/`。

模型参数、SSE 解析、事实纠错、蒸馏恢复、聊天失败处理或聊天停止/草稿相关变更，至少覆盖下列服务端与 feature 回归（仍从本目录运行）：

```bash
./gradlew :core:contracts:jvmTest :server:storage:jvmTest :server:llm:jvmTest \
  :server:jvmTest :feature:books:jvmTest :feature:persona:jvmTest \
  :feature:settings:jvmTest :feature:dialogue:jvmTest :feature:studio:jvmTest \
  :data:repository:jvmTest :app:shared:jvmTest \
  :server:compileKotlinJvm :server:compileAndroidMain
```

涉及 Android 页面时追加上面的 Android 检查及 debug 构建。任务输出 `NO-SOURCE` 表示没有对应测试，不能计为执行了测试用例。当前 CI 的默认回归集合见[工作流](../.github/workflows/android.yml)，不能用它代替受影响 feature 的本地验证。

## 提示词同步

内置提示词有两份，必须同步修改：

- `app/shared/src/commonMain/composeResources/files/prompts/**`
- `server/src/androidMain/assets/**`

仓库根 [prompts/](../prompts/) 是可编辑源目录。Android 默认通过 `AndroidPromptSource` 优先读取 assets，修改内置资源后需要重新打包；`ZAOMENG_PROMPTS_DIR` 仅作用于使用 `ResPromptSource` 的开发环境。具体文件位置、同步步骤和验证命令见[提示词维护说明](../prompts/README.md)。
