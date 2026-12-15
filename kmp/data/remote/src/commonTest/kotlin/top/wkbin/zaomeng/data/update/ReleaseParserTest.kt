package top.wkbin.zaomeng.data.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReleaseParserTest {
    private val trusted = "https://github.com/2004deng/zaomeng-personal/releases/download/v2.1.17-personal.43/androidApp-release.apk"

    private fun release(
        tag: String = "v2.1.17-personal.43",
        body: String = "造梦个人自用 APK，versionCode 209。",
        url: String = trusted,
        draft: Boolean = false,
        prerelease: Boolean = false,
    ) = """
        {
          "tag_name": "$tag",
          "body": "$body",
          "html_url": "https://github.com/2004deng/zaomeng-personal/releases/tag/$tag",
          "draft": $draft,
          "prerelease": $prerelease,
          "assets": [{"name": "androidApp-release.apk", "size": 9848896, "browser_download_url": "$url"}]
        }
    """.trimIndent()

    @Test
    fun `newer release from the personal repository is offered`() {
        val update = ReleaseParser.parse(release(), localVersionCode = 208)
        assertEquals("2.1.17-personal.43", update?.versionName)
        assertEquals(209, update?.versionCode)
        assertEquals(trusted, update?.downloadUrl)
        assertEquals(9848896L, update?.sizeBytes)
    }

    @Test
    fun `same or older version is not offered`() {
        assertNull(ReleaseParser.parse(release(), localVersionCode = 209))
        assertNull(ReleaseParser.parse(release(), localVersionCode = 300))
    }

    @Test
    fun `drafts prereleases and untrusted assets are ignored`() {
        assertNull(ReleaseParser.parse(release(draft = true), 208))
        assertNull(ReleaseParser.parse(release(prerelease = true), 208))
        assertNull(ReleaseParser.parse(release(url = "https://github.com/someone/else/releases/download/v1/app.apk"), 208))
    }

    @Test
    fun `release without a version code cannot be compared`() {
        assertNull(ReleaseParser.parse(release(body = "造梦个人自用 APK。"), 208))
        assertNull(ReleaseParser.parse("not json", 208))
    }
}
