# 交接：生图与内容安全（2026-12-18）

给新会话看的现状与待办。仓库：`/root/workspace/zaomeng-personal`，分支 `main`。

## 一句话现状

生图已接进章节与对话并通过 CI 发包（`.54`）。仍待办的是下方「已知缺口」里尚未做的项，
以及真机确认一次成功出图 / 各策略实际效果。

## 最近发布

| 版本 | versionCode | commit | 内容 |
|---|---|---|---|
| 2.1.21-personal.54 | 225 | `cddf143` | 生图接进章节与对话（场景图 / 每轮图 / 配图策略 / 章节配图） |
| 2.1.21-personal.53 | 224 | `7919408` | 内容安全审核从普通错误里分出来 |
| 2.1.21-personal.52 | 223 | `d862610` | 生图 180 秒超时，不再被 OkHttp 10 秒打断 |
| 2.1.21-personal.51 | 222 | `93d2027` | 失败原因不再被通用 500 吞掉；补 u1.6-lite |
| 2.1.21-personal.50 | 221 | `8055a5a` | 报错不再被截断或吞掉 |
| 2.1.21-personal.49 | 220 | `22c99ff` | 模型候选可滚动 + 自动填入 |
| 2.1.21-personal.48 | 219 | `0f35c6f` | 模型列表补内置推荐（`/models` 不返回生图模型） |

## 出包流程

```bash
cd kmp
./gradlew :app:androidApp:assembleDebug --offline --no-daemon --console=plain --max-workers=1 -Dorg.gradle.parallel=false
./gradlew :ciJvmTest --init-script ../.github/scripts/check_ci_jvm_tests.init.gradle \
  --offline --no-daemon --console=plain --max-workers=1 -Dorg.gradle.parallel=false --no-configuration-cache
git add kmp docs && git commit && git push origin main   # push 需要重试循环，网络不稳
```

CI 每次 push 自动出包：`versionCode = 171 + 运行号`，`versionName = 2.1.21-personal.<运行号>`。
源里的基线**不要手改**，CI 会覆盖。

下载产物：`api.github.com` 的资产接口单流只有 1KB/s 左右，**用 1MB 分片并行 curl**
（`-r start-end` 支持 206），10 路并行约 1 分钟下完；github.com 直链在这台机器上连不上。
校验脚本见 `/tmp/zaomeng-ci-<runId>-verify.py`（每次复制后替换 runId/version/commit/versionCode）。

签名证书必须保持 `f36ce6b8f2b8df4a5eed38c3cc1d78f420c266d2f5d10729f2cde137ad5608dc`。
**永远不要提交 `HANDOFF.md`**（用户自己的笔记），提交前校验：
`git diff HANDOFF.md | sha256sum` 应为 `8c21c96fae32bb511c2eeb2c0e8bdcdbe3114f89a54b9a59c5797fdb48d8822e`。

## 商汤日日新事实（已实测）

- 接口地址 `https://token.sensenova.cn/v1`；`api.sensenova.cn/v1/...` 一律 404。
- 生图：`POST {base}/images/generations`，`size` 支持 512–4096、32 的倍数、最大 3:1；
  `response_format` 可选 `b64_json` / `url`（url 24 小时过期）。
- 生图模型：`sensenova-u1.6-lite`（最新）、`u1.5-lite`、`u1.5-fast`、`u1-fast`；
  **`GET /v1/models` 不返回生图模型**，所以内置了一份目录（`ImageModelCatalog`）。
- `watermark` 默认 `true`；公测期设 `false` 可拿无水印原图（当前代码**还没传**）。
- 公测配额：每 5 小时 1500 次。
- 内容审核会回 `code=18 / invalid_request_error / Inappropriate input/output rejected for security reasons`，
  这不是故障，现在会显示成「模型服务的安全审核拒绝了这段内容」。

## 代码位置

- `kmp/server/.../services/ImageGenerationService.kt`：生图与模型列表，180 秒超时、`ImageGenerationException`、`guard()` 收口
- `kmp/server/.../services/ImageModelCatalog.kt`：内置模型目录与筛选
- `kmp/server/.../routes/PersonaRoutes.kt`：`/api/web/images/{model,models}`、`/personas/{character}/avatar/generate`
- `kmp/server/llm/.../ModelSse.kt`：上游错误映射（429 限流、内容审核、通用错误）
- `kmp/data/remote/.../ServerErrorMessages.kt`：`HttpResponse.userFacingError()`，客户端优先显示后端 `error` 文案
- `kmp/feature/persona/.../PersonaScreen.kt`：立绘对话框（候选可滚动、报错在列表上方、可长按复制）

## 待做：把生图接进对话与章节

已和用户拍板的设计（用户要求**用户自由选择**，不要写死行为）：

1. **统一图像资产**：`POST /api/web/runs/{run_id}/images/generate`，body `{target:{kind,id},prompt,size}`；
   落到 `runs/<run>/images/<kind>-<id>.png`，manifest 只存 version（照抄头像的 `mtime-size`），
   客户端 URL 带 version 防缓存。章节页加「配图」按钮，插图插在章节顶部。
2. **会话场景图 + 策略开关**：`settings/image-policy.txt` 存 `off|session|turn`，会话 manifest 可覆盖；
   `session` = 新会话出一张，挂聊天页顶部横幅，右侧「换场景图」；`turn` = 每轮异步出图。
3. **`turn` 模式异步化**：回复先正常显示，图好了再插进去，失败静默跳过。

章节默认**不自动**出图，但归档对话成章节时给一个「顺便生成插图」的勾选。

## 本轮已完成（2026-12-18）

- 服务端新增 `ImageAssetService` 与 `/api/web/runs/{run_id}/images/generate`、`GET /images/{kind}/{id}`、
  `GET/PUT /api/web/images/policy`、会话级 `PUT .../image-policy`；图像写入
  `runs/<run>/images/<kind>-<id>.png`，只在章节/session manifest 记录 mtime-size 版本。
- 章节：`ChapterDto.illustration_version`、章节卡片顶部插图与「配图」按钮、归档/转小说请求带
  `generate_illustration`，章节页归档对话框增加「顺便生成插图」勾选。
- 对话：全局 `settings/image-policy.txt`（off / session / turn，默认 off），会话 manifest 可覆盖；
  `session` 在新会话创建时生成场景图并显示为聊天页顶部横幅（右侧「换场景图」）；
  `turn` 在每轮提交后异步生图，客户端轮询 `turn_image_versions` 到位后插入该轮记录，失败静默跳过。
- 设置页新增「配图设置」；聊天工具面板新增会话级策略覆盖与手动生成场景图。
- 生图请求补上 `watermark:false`。
- 回归测试：`ImageAssetServiceTest`；`:ciJvmTest` 与 `:app:androidApp:assembleDebug` 已通过。
- 已发布 `v2.1.21-personal.54`（versionCode 225，commit `cddf143`）；
  本机 APK 在 `kmp/app/androidApp/build/outputs/ci-release/2.1.21-personal.54/androidApp-release.apk`，
  SHA-256 `e147441b17e4c314fc6302829ab883a5c557d497ca18c47580a738281f81663a`，签名与版本已校验。

## 立绘补齐（2026-12-18 续）

- **尺寸可选**：`ImageGenerationService.normalizeSize` 校验 512–4096、32 的倍数、最长边不超过
  最短边 3 倍；所有生图（含头像、章节配图等）走同一校验。立绘弹窗提供方形 / 竖版 / 长竖版 /
  横版预设并可直接填自定义尺寸。
- **自动拼提示词**：`PortraitPrompts` 按已保存人物档案的 `core_identity`、`gender`、
  `age_stage`、`appearance_feature`、`temperament_type`、`habit_action` 等拼画面描述；
  立绘弹窗画面描述留空即自动使用，生成后可在弹窗看到实际使用的描述。
- **多张候选与挑选**：新增 `POST /avatar/candidates`、`GET /avatar/candidates/{candidate_id}`、
  `POST /avatar/candidates/{candidate_id}/select`；一次生成 1–4 张（并行，部分失败保留成功张数），
  候选存 `runs/<run>/avatar-candidates/<角色名哈希>/`，点选后才覆盖头像；生成新批次、采用候选、
  上传头像或删除人物时清理候选目录。旧的 `/avatar/generate` 保留兼容。
- 回归：`ImageModelCatalogTest` 新增尺寸校验与多候选部分失败用例；新增 `PersonaPortraitTest`
  （档案拼词、候选不提前覆盖头像、采用后清理）。`:ciJvmTest`（18/18）与
  `:app:androidApp:assembleDebug` 已通过。

## 已知缺口（按性价比排序）

1. ~~立绘尺寸写死 `1024x1024`，没传 `watermark:false`~~——已完成（`watermark:false` 在 .54 已加，尺寸在续轮补齐）。
2. ~~生图没接「从人物档案自动拼提示词」~~——已完成（见上节）。
3. ~~一次只出一张、直接覆盖头像，没有多张挑选或预览确认~~——已完成（见上节）。
4. `SettingsManagementService.saveModelSettings/deleteProfile` 读改写无锁（`SimpleLock.withLock` 非 inline，要先把函数体抽成私有实现再包锁）。
5. compaction 后 `messages` 表旧行不回收（`DomainStore.kt:172-187`、`DomainDao.kt:76-93`），长期无界增长，改动有丢数据风险。
6. 头像主线程解码 + 重复请求（`SessionsScreen.kt:879`、`CardPlayScreen.kt:117`、`RunDetailScreen.kt:1345`）。
7. agent 页所有消息塞一个 LazyColumn item，无虚拟化、无自动滚底。

## 排查教训

- 报错被吞的根因几乎都是：路由 `catch (e: Exception)` 只回一句通用文案，或者压根没有 catch（落到 StatusPages 的 `Internal server error`）。
  新增路由时先想清楚「失败时用户能看到什么」。
- Ktor 的 HttpClient 不装 `HttpTimeout` 就走 OkHttp 默认 10 秒；慢接口必须显式设置。
- 改 `apply_patch` / `edit` 前先 `read` 精确行号；本轮多次因上下文不匹配出现重复声明。
- 全量验证：`:ciJvmTest` 要求 18/18 任务通过。
