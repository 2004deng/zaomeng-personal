package top.wkbin.zaomeng.ktor.plugins

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import kotlinx.coroutines.withContext
import top.wkbin.zaomeng.platform.platformIoDispatcher

/** 同步存储接口会等待 Room；在统一请求入口切换 IO，避免阻塞 Ktor 请求执行线程。 */
fun Application.configureStorageDispatch() {
    intercept(ApplicationCallPipeline.Call) {
        val path = call.request.path()
        if (path.startsWith("/api/web/") && path != "/api/web/health") {
            withContext(platformIoDispatcher) { proceed() }
        } else {
            proceed()
        }
    }
}
