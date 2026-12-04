package top.wkbin.zaomeng.feature.sessions

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionAvatarCacheTest {
    private fun avatar(name: String, version: String = "v1") = SessionAvatarReference("run", name, version)

    @Test
    fun keepsRecentlyVisibleAvatarsAndCanReloadEvictedOnes() {
        val cache = SessionAvatarCache(maxEntries = 2, maxBytes = 100)
        val first = avatar("first")
        val second = avatar("second")
        val third = avatar("third")
        cache.put(first, byteArrayOf(1))
        cache.put(second, byteArrayOf(2))
        assertTrue(cache.isLoaded(first))

        cache.put(third, byteArrayOf(3))

        assertFalse(cache.isLoaded(second))
        assertEquals(setOf(first.key, third.key), cache.snapshot().keys)
        cache.put(second, byteArrayOf(2))
        assertTrue(cache.isLoaded(second))
        assertEquals(2, cache.snapshot().size)
    }

    @Test
    fun boundsTotalBytesEvenWhenEntryLimitIsNotReached() {
        val cache = SessionAvatarCache(maxEntries = 10, maxBytes = 5)
        cache.put(avatar("first"), ByteArray(3))
        cache.put(avatar("second"), ByteArray(3))

        assertFalse(cache.isLoaded(avatar("first")))
        assertEquals(3, cache.snapshot().values.sumOf(ByteArray::size))
    }

    @Test
    fun replacesOldVersionAndAccountsForReplacementSize() {
        val cache = SessionAvatarCache(maxEntries = 3, maxBytes = 5)
        val original = avatar("same", "v1")
        val updated = avatar("same", "v2")
        cache.put(original, ByteArray(4))
        cache.put(updated, byteArrayOf(2))
        cache.put(avatar("other"), ByteArray(4))

        assertFalse(cache.isLoaded(original))
        assertTrue(cache.isLoaded(updated))
        assertContentEquals(byteArrayOf(2), cache.snapshot()[updated.key])
        assertEquals(5, cache.snapshot().values.sumOf(ByteArray::size))
    }

    @Test
    fun refusesOversizedAvatarWithoutEvictingUsableImages() {
        val cache = SessionAvatarCache(maxEntries = 3, maxBytes = 5)
        val small = avatar("small")
        cache.put(small, ByteArray(2))

        assertFalse(cache.put(avatar("too-large"), ByteArray(6)))

        assertTrue(cache.isLoaded(small))
        assertEquals(setOf(small.key), cache.snapshot().keys)
    }

    @Test
    fun removingObsoleteVersionClearsPublishedBytesAndReleasesBudget() {
        val cache = SessionAvatarCache(maxEntries = 3, maxBytes = 5)
        val original = avatar("same", "v1")
        val updated = avatar("same", "v2")
        cache.put(original, ByteArray(4))
        assertFalse(cache.isLoaded(updated))

        cache.remove(updated.key)

        assertTrue(cache.snapshot().isEmpty())
        cache.put(avatar("other"), ByteArray(4))
        cache.put(updated, byteArrayOf(2))
        assertTrue(cache.isLoaded(updated))
        assertEquals(2, cache.snapshot().size)
    }

    @Test
    fun repeatedVersionUpdatesDoNotAccumulateKeysOrBytes() {
        val cache = SessionAvatarCache(maxEntries = 3, maxBytes = 5)
        repeat(100) { version ->
            cache.put(avatar("same", version.toString()), ByteArray(2))
        }

        assertEquals(1, cache.snapshot().size)
        assertTrue(cache.isLoaded(avatar("same", "99")))
        assertFalse(cache.isLoaded(avatar("same", "98")))
    }
}
