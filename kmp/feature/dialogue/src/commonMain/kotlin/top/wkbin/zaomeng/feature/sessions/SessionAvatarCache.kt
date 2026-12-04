package top.wkbin.zaomeng.feature.sessions

internal const val SESSION_AVATAR_LIMIT = 5

internal data class SessionAvatarReference(
    val runId: String,
    val character: String,
    val version: String,
) {
    /** UI identity stays stable when an avatar version changes. */
    val key: String get() = "$runId|$character"
}

/** Main-thread cache bounded by both compressed bytes and number of avatars. */
internal class SessionAvatarCache(
    private val maxEntries: Int = 64,
    private val maxBytes: Long = 8L * 1024 * 1024,
) {
    init {
        require(maxEntries > 0 && maxBytes > 0)
    }

    private data class Entry(val version: String, val bytes: ByteArray)

    private val entries = LinkedHashMap<String, Entry>()
    private var byteCount = 0L

    fun isLoaded(avatar: SessionAvatarReference): Boolean {
        val entry = entries[avatar.key] ?: return false
        if (entry.version != avatar.version) return false
        entries.remove(avatar.key)
        entries[avatar.key] = entry
        return true
    }

    fun put(avatar: SessionAvatarReference, bytes: ByteArray): Boolean {
        if (bytes.size > maxBytes) return false
        remove(avatar.key)
        entries[avatar.key] = Entry(avatar.version, bytes)
        byteCount += bytes.size
        while (entries.size > maxEntries || byteCount > maxBytes) {
            remove(entries.keys.first())
        }
        return true
    }

    fun remove(key: String) {
        entries.remove(key)?.let { byteCount -= it.bytes.size }
    }

    fun snapshot(): Map<String, ByteArray> = entries.mapValues { it.value.bytes }
}
