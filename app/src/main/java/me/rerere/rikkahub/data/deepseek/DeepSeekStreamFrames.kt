package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 网页接口的报错不走 HTTP 状态码：限流（“消息发送过于频繁”）、服务器繁忙、内容过滤都以
 * `event: hint` / `event: toast` / `event: close` 的 SSE 帧返回。以前这些帧被当成普通 patch 丢掉，
 * 于是一轮对话以空回复结束。这里把它们翻译成用户可以看懂的失败原因。
 */
internal data class DeepSeekStreamFailure(
    val message: String,
    /** 服务端明确要求稍后重试（限流）时为 true */
    val rateLimited: Boolean = false,
)

private val FINISH_REASON_MESSAGES = mapOf(
    "rate_limit_reached" to
        "DeepSeek is rate limiting this account (messages sent too frequently). Wait a minute and try again.",
    "content_filter" to "DeepSeek blocked this reply with its content filter.",
    "sensitive_content" to "DeepSeek blocked this reply with its content filter.",
    "insufficient_balance" to "The DeepSeek account has insufficient balance.",
    "quota_exhausted" to "The DeepSeek account has reached its usage limit.",
    "invalid_token" to "The DeepSeek login expired. Sign in again.",
    "need_login" to "The DeepSeek login expired. Sign in again.",
)

/** 返回非 null 表示这一帧是错误，本轮应当以该原因失败，而不是继续等空正文。 */
internal fun deepSeekStreamFailure(event: String, payload: JsonElement): DeepSeekStreamFailure? {
    val obj = payload as? JsonObject ?: return if (event == "error") {
        DeepSeekStreamFailure(payload.messageText())
    } else {
        null
    }

    val finishReason = obj.stringValue("finish_reason")
    val type = obj.stringValue("type")
    val message = obj.stringValue("msg")
        ?: obj.stringValue("message")
        ?: obj.stringValue("content")
        ?: obj.errorText()

    if (event == "error") {
        return DeepSeekStreamFailure(message ?: "DeepSeek returned an error.")
    }

    val code = obj.stringValue("code")?.toIntOrNull() ?: 0
    if (code != 0) {
        return DeepSeekStreamFailure(message ?: "DeepSeek returned error code $code.")
    }

    if (event == "hint" || event == "toast") {
        val isError = type == "error" ||
            obj.stringValue("clear_response") == "true" ||
            finishReason in FINISH_REASON_MESSAGES
        if (isError) {
            val reason = FINISH_REASON_MESSAGES[finishReason]
            return DeepSeekStreamFailure(
                message = reason ?: message ?: "DeepSeek rejected this message.",
                rateLimited = finishReason == "rate_limit_reached",
            )
        }
    }

    if (event == "close") {
        val reason = FINISH_REASON_MESSAGES[finishReason]
        if (reason != null) {
            return DeepSeekStreamFailure(reason, rateLimited = finishReason == "rate_limit_reached")
        }
    }

    val error = obj["error"]
    if (error != null && error !is kotlinx.serialization.json.JsonNull) {
        return DeepSeekStreamFailure(error.messageText())
    }
    return null
}

internal fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/**
 * 200 但不是 SSE 的响应体（账号被静音等）：`{"data":{"biz_code":5,"biz_msg":"user is muted"}}`
 * 解析成一句能看懂的原因；结构完全无法解析时返回 null，由调用方原样报出。
 */
internal fun deepSeekNonSseMessage(payload: String, json: Json): DeepSeekNonSseFailure? {
    val envelope = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return null
    val data = envelope["data"] as? JsonObject
    val bizCode = data?.stringValue("biz_code")?.toIntOrNull() ?: 0
    val code = envelope.stringValue("code")?.toIntOrNull() ?: 0
    val bizMessage = data?.stringValue("biz_msg")
    val muteUntil = data?.stringValue("mute_until")
    val message = when {
        bizCode == 5 || bizMessage?.contains("muted", ignoreCase = true) == true ->
            "This DeepSeek account is muted${muteUntil?.let { " until $it" } ?: ""}. " +
                "Wait a minute, or sign in with another account."
        bizCode != 0 -> bizMessage ?: "DeepSeek rejected the request (biz_code $bizCode)."
        else -> envelope.stringValue("msg")
            ?: deepSeekStreamFailure("error", envelope)?.message
            ?: "DeepSeek rejected the request."
    }
    val rateLimited = bizCode == 5 || isDeepSeekRateLimitText(bizMessage) || isDeepSeekRateLimitText(message)
    return DeepSeekNonSseFailure(message = message, code = if (code != 0) code else bizCode, rateLimited = rateLimited)
}

internal data class DeepSeekNonSseFailure(
    val message: String,
    val code: Int,
    /** 账号被静音或限流时为 true：换账号才可能继续 */
    val rateLimited: Boolean = false,
)

/** 上游用词很随意：“消息发送过于频繁”“rate_limit_reached”“user is muted”都表示同一件事 */
internal fun isDeepSeekRateLimitText(text: String?): Boolean {
    val lowered = text?.lowercase() ?: return false
    return RATE_LIMIT_MARKERS.any { lowered.contains(it) }
}

private val RATE_LIMIT_MARKERS = listOf(
    "rate limit",
    "rate_limit",
    "too frequent",
    "too many",
    "frequently",
    "muted",
)

internal fun JsonElement.messageText(): String = when (this) {
    is JsonPrimitive -> contentOrNull?.takeIf { it.isNotBlank() } ?: "DeepSeek returned an error."
    is JsonObject -> stringValue("message") ?: stringValue("msg") ?: stringValue("detail") ?: toString()
    else -> toString()
}

private fun JsonObject.errorText(): String? = (this["error"])?.messageText()

/** HTTP 里表示“凭证不被接受”的状态码 */
private val AUTH_REQUIRED_STATUSES = setOf(401, 403)

/** 上游把凭证问题写在 message 里的常见措辞 */
private val AUTH_MESSAGE_MARKERS = listOf(
    "invalid_token",
    "invalid token",
    "token expired",
    "unauthorized",
    "not logged in",
    "login required",
    "authorization failed",
)

/** 网页登录过期时上游会拒掉请求，需要重新换取 access token 再试 */
internal fun Throwable.isDeepSeekAuthFailure(): Boolean {
    if (this !is DeepSeekApiException) return false
    if (httpStatus in AUTH_REQUIRED_STATUSES) return true
    val text = message.orEmpty().lowercase()
    return AUTH_MESSAGE_MARKERS.any { text.contains(it) }
}

/** 交给用户看的提示：不带上游原文，避免出现 “Authorization Failed (invalid token)” 这类括号噪音 */
internal fun deepSeekAuthError() = DeepSeekApiException(
    httpStatus = 401,
    code = 40003,
    message = "DeepSeek rejected the request as unauthorized. Try again, or sign in again in Settings → Providers.",
)
