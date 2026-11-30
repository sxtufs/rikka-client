package me.rerere.rikkahub.data.deepseek

internal data class DeepSeekCachedSession(
    val sessionId: String,
    val parentMessageId: String?,
    /** 上一轮实际发出去的完整 prompt，用来算出这一轮的新增尾部 */
    val sentPrompt: String,
    val updatedAt: Long,
)

/**
 * 每个对话在网页端保留一个会话，只把新增的尾部发给上游。
 *
 * 每次请求重发整段历史会让 DeepSeek 在每个消息里重复内嵌之前的轮次（平方级膨胀），
 * 是账号被静音、随后只能收到空回复的主要诱因，所以这里按对话缓存 session 与 parent message id。
 */
internal class DeepSeekSessionCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val entries = object : LinkedHashMap<String, DeepSeekCachedSession>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DeepSeekCachedSession>): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String, now: Long = System.currentTimeMillis()): DeepSeekCachedSession? {
        val entry = entries[key] ?: return null
        if (now - entry.updatedAt > ttlMillis) {
            entries.remove(key)
            return null
        }
        return entry
    }

    @Synchronized
    fun put(key: String, entry: DeepSeekCachedSession) {
        entries[key] = entry
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 30 * 60 * 1000L
        const val DEFAULT_MAX_ENTRIES = 32
    }
}

/**
 * 能否只发送 [prompt] 相对缓存会话多出来的尾部：会话还在、有上一轮的回复 id，
 * 并且新 prompt 就是上一轮 prompt 的延伸（用户改了历史或重新生成时不成立，要退回新会话）。
 */
internal fun canReuseSession(cached: DeepSeekCachedSession?, prompt: String): Boolean =
    cached != null && cached.parentMessageId != null &&
        prompt.length > cached.sentPrompt.length &&
        prompt.startsWith(cached.sentPrompt)
