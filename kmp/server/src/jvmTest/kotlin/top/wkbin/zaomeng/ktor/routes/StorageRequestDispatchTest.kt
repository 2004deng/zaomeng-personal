package top.wkbin.zaomeng.ktor.routes

import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.response.respondText
import io.ktor.server.application.call
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get as getRoute
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeString
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path
import okio.Path.Companion.toPath
import top.wkbin.zaomeng.db.DocumentStore
import top.wkbin.zaomeng.db.RoomDocumentStore
import top.wkbin.zaomeng.db.buildZaomengDatabase
import top.wkbin.zaomeng.db.getDatabaseBuilder
import top.wkbin.zaomeng.ktor.services.StorageService
import top.wkbin.zaomeng.ktor.plugins.configureStorageDispatch
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StorageRequestDispatchTest {
    @Test
    fun `blocked Room storage does not starve production request dispatch`() = blockedStorageDoesNotStarveHealth(false)

    @Test
    fun `blocked Room storage does not starve development request dispatch`() = blockedStorageDoesNotStarveHealth(true)

    private fun blockedStorageDoesNotStarveHealth(developmentMode: Boolean) {
        val file = File.createTempFile("zaomeng-request-dispatch-", ".db").apply { deleteOnExit() }
        val db = buildZaomengDatabase(getDatabaseBuilder(file.absolutePath.toPath()))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val root = "/virtual/dispatch".toPath()
        val delegate = RoomDocumentStore(db)
        delegate.writeBytes(root / "runs" / "run-a" / "run_manifest.json", "{\"run_id\":\"run-a\"}".encodeToByteArray(), 1L)
        val documents = object : DocumentStore by delegate {
            override fun listFiles(path: Path): List<Path> {
                if (path == root / "runs") {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS)) { "Test did not release blocked storage" }
                }
                return delegate.listFiles(path)
            }
        }
        val storage = StorageService(root, documents)
        try {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { requestDispatcher ->
                testApplication {
                    engine { dispatcher = requestDispatcher }
                    serverConfig { this.developmentMode = developmentMode }
                    application {
                        install(ContentNegotiation) { json() }
                        configureStorageDispatch()
                        routing {
                            healthRoute()
                            runsRoute(storage)
                        }
                    }
                    coroutineScope {
                        val blocked = async(Dispatchers.Default) { client.get("/api/web/runs") }
                        val healthStatus = try {
                            withTimeout(5_000) { entered.await() }
                            withTimeoutOrNull(1_000) { client.get("/api/web/health").status }
                        } finally {
                            release.countDown()
                        }
                        assertNotNull(healthStatus, "Blocking storage must not monopolize the request dispatcher")
                        assertEquals(HttpStatusCode.OK, healthStatus)
                        assertEquals(HttpStatusCode.OK, blocked.await().status)
                    }
                }
            }
        } finally {
            release.countDown()
            db.close()
        }
    }

    @Test
    fun `SSE first frame and health stay responsive during a blocked production writer`() = streamingWriterDoesNotStarveHealth(false)

    @Test
    fun `SSE first frame and health stay responsive during a blocked development writer`() = streamingWriterDoesNotStarveHealth(true)

    @Test
    fun `a production request timeout cancels its IO handler`() = requestTimeoutReachesHandler(false)

    @Test
    fun `a development request timeout cancels its IO handler`() = requestTimeoutReachesHandler(true)

    private fun requestTimeoutReachesHandler(developmentMode: Boolean) {
        val finished = CompletableDeferred<Unit>()
        testApplication {
            serverConfig { this.developmentMode = developmentMode }
            application {
                intercept(ApplicationCallPipeline.Plugins) {
                    try {
                        withTimeout(1_000) { proceed() }
                    } catch (cancelled: TimeoutCancellationException) {
                        call.respondText("Request timed out", status = HttpStatusCode.RequestTimeout)
                    }
                }
                configureStorageDispatch()
                routing {
                    getRoute("/api/web/dispatch-cancellation") {
                        try {
                            awaitCancellation()
                        } finally {
                            finished.complete(Unit)
                        }
                    }
                }
            }
            val response = withTimeout(5_000) { client.get("/api/web/dispatch-cancellation") }
            assertEquals(HttpStatusCode.RequestTimeout, response.status)
            assertTrue(finished.isCompleted, "The IO handler must finish before the timed-out request returns")
        }
    }

    private fun streamingWriterDoesNotStarveHealth(developmentMode: Boolean) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { requestDispatcher ->
                testApplication {
                    engine { dispatcher = requestDispatcher }
                    serverConfig { this.developmentMode = developmentMode }
                    application {
                        install(ContentNegotiation) { json() }
                        configureStorageDispatch()
                        routing {
                            healthRoute()
                            getRoute("/api/web/dispatch-test-stream") {
                                call.respondBytesWriter(ContentType.Text.EventStream) {
                                    writeString("data: first\n\n")
                                    flush()
                                    entered.complete(Unit)
                                    check(release.await(10, TimeUnit.SECONDS)) { "Test did not release the writer" }
                                    writeString("data: last\n\n")
                                }
                            }
                        }
                    }
                    client.prepareGet("/api/web/dispatch-test-stream").execute { response ->
                        try {
                            withTimeout(5_000) { entered.await() }
                            val firstLine = withTimeout(5_000) { response.bodyAsChannel().readLine() }
                            assertEquals("data: first", firstLine, "The first frame must arrive before the writer finishes")
                            val status = withTimeoutOrNull(1_000) { client.get("/api/web/health").status }
                            assertNotNull(status, "A synchronous writer must not monopolize request dispatch")
                            assertEquals(HttpStatusCode.OK, status)
                        } finally {
                            release.countDown()
                        }
                    }
                }
            }
        } finally {
            release.countDown()
        }
    }
}
