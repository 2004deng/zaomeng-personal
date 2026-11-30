package top.wkbin.zaomeng.ktor.services

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.platform.FileSecureKeyValueStore
import kotlin.test.*

class DistillRecoveryTest {
    @Test
    fun `stop acknowledges running then publishes stopped only after worker exit`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture { f ->
            f.reply = { entered.countDown(); release.await(10, TimeUnit.SECONDS); profile() }
            f.seed()
            f.ops.resumeDistill("run-1")
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val acknowledgement = f.management.stopRun("run-1")
            assertEquals("running", acknowledgement["status"]?.jsonPrimitive?.content)
            assertEquals("stopping", acknowledgement["progress"]?.jsonObject?.get("stage")?.jsonPrimitive?.content)
            assertTrue(acknowledgement["control"]!!.jsonObject["stop_requested"]!!.jsonPrimitive.boolean)
            f.awaitIdle()
            val stopped = f.manifest()
            assertEquals("stopped", stopped["status"]?.jsonPrimitive?.content)
            assertFalse(stopped["control"]!!.jsonObject["stop_requested"]!!.jsonPrimitive.boolean)
            release.countDown()
            assertFalse(f.storage.isFile(f.profileFile("甲")))
            assertEquals("stopped", f.manifest()["status"]?.jsonPrimitive?.content)
        }
        release.countDown()
    }

    @Test
    fun `partial character failure resumes only unfinished profiles and retains graph failure`() = runBlocking {
        fixture { f ->
            val failFirst = AtomicBoolean(true)
            f.reply = { request ->
                val prompt = request["messages"].toString()
                when {
                    "目标角色：甲" in prompt && failFirst.get() -> "invalid profile"
                    "目标角色：" in prompt -> profile()
                    failFirst.get() -> "invalid graph"
                    else -> graph()
                }
            }
            f.seed()
            f.ops.resumeDistill("run-1")
            f.awaitIdle()
            val partial = f.manifest()
            assertEquals("ready", partial["status"]?.jsonPrimitive?.content)
            assertFalse(partial["success"]!!.jsonPrimitive.boolean)
            assertEquals("部分完成", partial["summary"]!!.jsonObject["status_text"]!!.jsonPrimitive.content)
            assertEquals(listOf("乙"), partial["progress"]!!.jsonObject["completed_characters"].stringList())
            assertEquals(listOf("甲"), partial["progress"]!!.jsonObject["failed_characters"].stringList())
            assertEquals("failed", partial["progress"]!!.jsonObject["graph_status"]!!.jsonPrimitive.content)
            assertTrue(partial["progress"]!!.jsonObject["character_errors"]!!.jsonObject["甲"]!!.jsonPrimitive.content.isNotBlank())
            val preserved = f.storage.readText(f.profileFile("乙"))
            val firstCalls = f.requests.size
            failFirst.set(false)
            f.ops.resumeDistill("run-1")
            f.awaitIdle()
            assertEquals(preserved, f.storage.readText(f.profileFile("乙")))
            assertEquals(2, f.requests.size - firstCalls, "one unfinished profile and one graph")
            assertTrue(f.manifest()["success"]!!.jsonPrimitive.boolean)
            assertEquals(emptyList(), f.manifest()["progress"]!!.jsonObject["failed_characters"].stringList())
            assertTrue(f.manifest()["progress"]!!.jsonObject["character_errors"]!!.jsonObject.isEmpty())
        }
    }

    @Test
    fun `relation-only retry does not generate profiles or clear failed-character diagnostics`() = runBlocking {
        fixture { f ->
            f.seed(completed = listOf("甲"), failed = listOf("乙"))
            val kept = f.storage.readText(f.profileFile("甲"))
            f.reply = { graph() }
            f.ops.retryRelations("run-1")
            f.awaitIdle()
            assertEquals(1, f.requests.size)
            assertFalse("目标角色：" in f.requests.single()["messages"].toString())
            assertEquals(kept, f.storage.readText(f.profileFile("甲")))
            assertFalse(f.storage.isFile(f.profileFile("乙")))
            val progress = f.manifest()["progress"]!!.jsonObject
            assertEquals(listOf("乙"), progress["failed_characters"].stringList())
            assertEquals("旧错误", progress["character_errors"]!!.jsonObject["乙"]!!.jsonPrimitive.content)
            assertEquals("complete", progress["graph_status"]!!.jsonPrimitive.content)
            assertEquals("部分完成", f.manifest()["summary"]!!.jsonObject["status_text"]!!.jsonPrimitive.content)
            assertEquals("保留", f.manifest()["quality"]!!.jsonObject["sentinel"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `graph failure keeps previous graph and can resume after all profiles completed`() = runBlocking {
        fixture { f ->
            f.seed(completed = listOf("甲", "乙"))
            val oldGraph = f.storage.getRunDirectory("run-1") / "artifacts/relations/book.relations.md"
            val oldText = "---\nnovel_id: book\nrelations:\n  丙_丁:\n    relation: 手工保留\n---\n# RELATION_GRAPH\n"
            f.storage.writeTextAtomically(oldGraph, oldText)
            f.reply = { "invalid graph" }
            f.ops.retryRelations("run-1")
            f.awaitIdle()
            assertEquals(oldText, f.storage.readText(oldGraph))
            assertContains(f.manifest()["progress"]!!.jsonObject["message"]!!.jsonPrimitive.content, "关系图失败")
            assertFalse(f.manifest()["success"]!!.jsonPrimitive.boolean)
            f.reply = { graph() }
            f.ops.resumeDistill("run-1")
            f.awaitIdle()
            assertTrue(f.manifest()["success"]!!.jsonPrimitive.boolean)
            assertEquals(2, f.requests.size)
            assertContains(f.storage.readText(oldGraph), "手工保留")
        }
    }

    @Test
    fun `persisted interrupted graph remains independently recoverable`() = runBlocking {
        fixture { f ->
            f.seed(completed = listOf("甲", "乙"))
            f.storage.updateRunManifest("run-1") { old -> buildJsonObject {
                old.forEach { (k, v) -> put(k, v) }
                put("status", "running")
                put("progress", buildJsonObject {
                    old["progress"]!!.jsonObject.forEach { (k, v) -> put(k, v) }
                    put("graph_status", "running")
                })
            } }
            f.executor.markPersistedRunsInterrupted()
            assertEquals("stopped", f.manifest()["progress"]!!.jsonObject["graph_status"]!!.jsonPrimitive.content)
            assertEquals("interrupted", f.manifest()["progress"]!!.jsonObject["stage"]!!.jsonPrimitive.content)
            assertEquals(2, f.manifest()["summary"]!!.jsonObject["characters_total"]!!.jsonPrimitive.int)
            f.reply = { graph() }
            f.ops.resumeDistill("run-1")
            f.awaitIdle()
            assertEquals(1, f.requests.size)
            assertTrue(f.manifest()["success"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun `terminal state preserves total plan and completed progress on stop or fatal failure`() {
        val source = buildJsonObject {
            put("locked_characters", listOf("甲", "乙", "丙").toJsonArray())
            put("progress", buildJsonObject {
                put("completed_characters", listOf("甲").toJsonArray())
                put("graph_status", "running")
            })
        }
        val stopped = finishDistillManifest(source, "now", stopped = true)
        assertEquals(3, stopped["summary"]!!.jsonObject["characters_total"]!!.jsonPrimitive.int)
        assertEquals(1, stopped["summary"]!!.jsonObject["characters_completed"]!!.jsonPrimitive.int)
        val failed = finishDistillManifest(source, "now", fatalError = "本地存储失败")
        assertEquals("ready", failed["status"]!!.jsonPrimitive.content)
        assertEquals(1, failed["summary"]!!.jsonObject["characters_completed"]!!.jsonPrimitive.int)
        assertFalse(failed["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `resume and graph retry reject a stopping run and missing source before mutation`() = runBlocking {
        fixture { f ->
            f.seed()
            f.storage.updateRunManifest("run-1") { old -> buildJsonObject {
                old.forEach { (k, v) -> put(k, v) }
                put("status", "running")
                put("control", buildJsonObject { put("stop_requested", true) })
            } }
            assertFailsWith<IllegalArgumentException> { f.ops.resumeDistill("run-1") }
            assertFailsWith<IllegalArgumentException> { f.ops.retryRelations("run-1") }
            f.storage.updateRunManifest("run-1") { old -> buildJsonObject {
                old.forEach { (k, v) -> if (k != "novel_path") put(k, v) }
                put("status", "stopped")
            } }
            val before = f.manifest()
            assertFailsWith<NoSuchElementException> { f.ops.retryRelations("run-1") }
            assertEquals(before, f.manifest())
            f.storage.updateRunManifest("run-1") { old -> buildJsonObject {
                old.forEach { (k, v) -> put(k, v) }
                put("novel_sources", buildJsonArray { add(buildJsonObject {
                    put("source_path", (f.storage.getRunDirectory("run-1") / "missing.txt").toString())
                }) })
            } }
            val missingStoredSource = f.manifest()
            assertFailsWith<NoSuchElementException> { f.ops.resumeDistill("run-1") }
            assertFailsWith<NoSuchElementException> { f.ops.retryRelations("run-1") }
            assertEquals(missingStoredSource, f.manifest())
            assertTrue(f.requests.isEmpty())
        }
    }

    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture()
        try { block(f) } finally { f.close() }
    }

    private class Fixture {
        val directory = Files.createTempDirectory("zaomeng-distill-recovery")
        private val root = directory.toString().toPath()
        val storage = StorageService(root)
        private val keys = ModelApiKeyService(FileSecureKeyValueStore(root / "test.properties"))
        val client = LlmClient(keys, storage)
        val executor = DistillExecutor(storage, client, null)
        val management = RunManagementService(storage, executor)
        val ops = RunOperationsService(storage, management, RunPackageService(storage), executor)
        val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
        @Volatile var reply: (JsonObject) -> String = { graph() }
        private val threads = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/v1/chat/completions") { exchange -> exchange.use {
                val request = Json.parseToJsonElement(it.requestBody.readBytes().decodeToString()).jsonObject
                requests += request
                val content = reply(request)
                val response = buildJsonObject {
                    put("model", "local")
                    put("choices", buildJsonArray { add(buildJsonObject {
                        put("index", 0); put("finish_reason", "stop")
                        put("message", buildJsonObject { put("role", "assistant"); put("content", content) })
                    }) })
                }.toString().encodeToByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            } }
            start()
        }
        init {
            SettingsManagementService(storage, keys).saveModelSettings("openai-compatible", "local", "http://127.0.0.1:${server.address.port}/v1", "test-key")
        }
        fun seed(completed: List<String> = emptyList(), failed: List<String> = emptyList()) {
            val run = storage.getRunDirectory("run-1")
            storage.writeTextAtomically(run / "source.txt", "甲与乙一起出发。甲说你好，乙点头答应。")
            completed.forEach { storage.writeTextAtomically(profileFile(it), "---\ncore_identity: 已完成的$it\n---\n") }
            storage.writeRunManifest("run-1", buildJsonObject {
                put("run_id", "run-1"); put("novel_id", "book"); put("novel_path", (run / "source.txt").toString())
                put("status", "stopped"); put("locked_characters", listOf("甲", "乙").toJsonArray())
                put("progress", buildJsonObject {
                    put("completed_characters", completed.toJsonArray()); put("failed_characters", failed.toJsonArray())
                    put("graph_status", "failed")
                    put("character_errors", buildJsonObject { failed.forEach { put(it, "旧错误") } })
                })
                put("quality", buildJsonObject { put("sentinel", "保留") })
            })
        }
        fun profileFile(name: String) = storage.getRunDirectory("run-1") / "artifacts/characters/book/$name/PROFILE.md"
        fun manifest() = requireNotNull(storage.readRunManifest("run-1"))
        suspend fun awaitIdle() = withTimeout(20_000) { while (executor.isRunning("run-1")) delay(10) }
        suspend fun close() {
            executor.stopAndWait("run-1", 0)
            client.close()
            server.stop(0)
            threads.shutdownNow()
            check(directory.toAbsolutePath().fileName.toString().startsWith("zaomeng-distill-recovery"))
            directory.toFile().deleteRecursively()
        }
    }

    private companion object {
        fun profile() = ProfileQualityAnalyzer.REPAIRABLE_FIELDS.joinToString("\n") { "- $it: " }
        fun graph() = "# RELATION_GRAPH\n## 甲_乙\n- relation: 同伴\n- trust: 5\n"
    }
}
