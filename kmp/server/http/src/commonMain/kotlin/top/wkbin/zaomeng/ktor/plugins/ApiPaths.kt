package top.wkbin.zaomeng.ktor.plugins

/** 健康检查端点：既不认证，也不进入存储 IO 上下文。 */
const val HEALTH_PATH = "/api/web/health"

/**
 * `/api/web/` 下除健康检查外的 API 路径。
 *
 * 认证与存储 IO 边界共用这一判据，避免两处各自维护同一段前缀字符串。
 */
fun isProtectedApiPath(path: String): Boolean =
    path.startsWith("/api/web/") && path != HEALTH_PATH
