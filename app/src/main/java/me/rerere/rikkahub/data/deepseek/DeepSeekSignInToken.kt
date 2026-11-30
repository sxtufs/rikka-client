package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * chat.deepseek.com 只在网页登录后把令牌放在 localStorage 的 `userToken` 里，
 * 值可能是裸 JWT，也可能被包成 `{"value":"<jwt>","__version":"0"}`；
 * 而 `WebView.evaluateJavascript` 返回的又是整个结果的 JSON 字符串字面量。
 * 这里把这些包装层层剥掉，只留下能放进 Authorization 头的令牌。
 */
object DeepSeekSignInToken {
    private val json = Json { ignoreUnknownKeys = true }

    fun extract(rawJavascriptResult: String?): String {
        val value = unwrapJavascriptString(rawJavascriptResult)
        return unwrapStoredValue(value)
    }

    fun unwrapJavascriptString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        return (element as? JsonPrimitive)?.content.orEmpty()
    }

    fun unwrapStoredValue(value: String): String {
        val trimmed = value.trim()
        if (!trimmed.startsWith("{")) return trimmed
        val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
        val container = element as? JsonObject ?: return trimmed
        val inner = container["value"] as? JsonPrimitive ?: return trimmed
        return inner.content.trim()
    }

    /**
     * 只保留 DeepSeek 自己用来校验 Web 会话的 cookie，其余统计类 cookie 不保存。
     */
    fun cookieHeader(rawCookie: String?): String {
        return rawCookie
            .orEmpty()
            .split(';')
            .map { it.trim() }
            .filter { it.startsWith("ds_session_id=") || it.startsWith("smidV2=") }
            .joinToString("; ")
    }

    /**
     * `CookieManager.getCookie` 返回 `a=1; b=2`，这里取出 cookie 名，用来逐个过期删掉，
     * 让每次打开登录页都是从登录表单开始，而不是直接进上一个账号。
     */
    fun cookieNames(rawCookie: String?): List<String> {
        return rawCookie
            .orEmpty()
            .split(';')
            .map { it.substringBefore('=').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
