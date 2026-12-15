package top.wkbin.zaomeng.feature.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 应用与支持页展示的链接必须指向个人仓库，并与实际书卷包数据源一致。 */
class SupportLinksTest {
    @Test
    fun `project and release links point at the personal repository`() {
        assertEquals("https://github.com/2004deng/zaomeng-personal", SupportLinks.PROJECT)
        assertEquals(SupportLinks.PROJECT + "/releases", SupportLinks.RELEASES)
        assertTrue(SupportLinks.RELEASES_LABEL.endsWith("/releases"))
        assertTrue(SupportLinks.PROJECT_LABEL.startsWith("github.com/2004deng/"))
    }

    @Test
    fun `library link stays on the repository the app actually downloads from`() {
        assertEquals("https://github.com/wkbin/zaomeng-library", SupportLinks.LIBRARY)
        assertEquals("github.com/wkbin/zaomeng-library", SupportLinks.LIBRARY_LABEL)
    }
}
