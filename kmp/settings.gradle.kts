// CI（GitHub Actions 等境外环境）直连 maven.aliyun.com 不稳定：Maven 仓库连接错误会
// 直接判定解析失败，不会回退到下一个仓库。因此 CI 下官方仓库优先、阿里云镜像兜底；
// 本机（国内网络）保持阿里云优先以加速依赖下载。
// 下面的仓库顺序由 CI 环境变量决定；GitHub Actions 会设置 CI=true。
pluginManagement {
    val mirrorFirst = System.getenv("CI").isNullOrBlank()
    repositories {
        if (mirrorFirst) {
            // 本机：阿里云镜像优先，官方仓库兜底。
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/central")
        }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
        if (!mirrorFirst) {
            // CI：官方仓库优先，阿里云镜像兜底。
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/central")
        }
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
val mirrorFirst = System.getenv("CI").isNullOrBlank()
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (mirrorFirst) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central") {
                content {
                    // Aliyun 镜像未同步 io.github.yuroyami 的 KMP 变体构件（kitearchive-jvm 404），
                    // 该组强制走 mavenCentral()，避免解析成 native klib。
                    excludeGroupByRegex("io\\.github\\.yuroyami.*")
                }
            }
        }
        google()
        mavenCentral()
        if (!mirrorFirst) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central") {
                content {
                    excludeGroupByRegex("io\\.github\\.yuroyami.*")
                }
            }
        }
    }
}

rootProject.name = "Zaomeng"
include(":core:contracts")
include(":core:domain")
include(":core:runtime")
include(":data:remote")
include(":data:repository")
include(":feature:books")
include(":feature:dialogue")
include(":feature:persona")
include(":feature:settings")
include(":feature:studio")
include(":server")
include(":server:storage")
include(":server:llm")
include(":server:http")
include(":ui:shared")
include(":plugins-api")
include(":builtin-plugins")
include(":app:shared")
include(":app:androidApp")
