package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekStreamFramesTest {
    private fun payload(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject {
        pairs.forEach { (key, value) -> put(key, value) }
    }

    @Test
    fun `rate limit hint becomes a readable failure`() {
        val failure = deepSeekStreamFailure(
            event = "hint",
            payload = payload("finish_reason" to "rate_limit_reached", "type" to "error", "content" to "发送过于频繁"),
        )
        assertNotNull(failure)
        assertTrue(failure!!.rateLimited)
        assertTrue(failure.message.contains("rate limiting"))
    }

    @Test
    fun `toast error content is surfaced`() {
        val failure = deepSeekStreamFailure(
            event = "toast",
            payload = payload("type" to "error", "content" to "The server is busy"),
        )
        assertEquals("The server is busy", failure?.message)
    }

    @Test
    fun `ordinary toast is ignored`() {
        assertNull(deepSeekStreamFailure(event = "toast", payload = payload("content" to "Copied")))
    }

    @Test
    fun `normal patch frame is not an error`() {
        val frame = Json.parseToJsonElement(
            """{"v":{"response":{"message_id":1,"fragments":[{"id":1,"type":"RESPONSE","content":"hi"}]},"accumulated_token_usage":3}}"""
        )
        assertNull(deepSeekStreamFailure(event = "", frame))
    }

    @Test
    fun `close frame with rate limit reason is an error`() {
        val failure = deepSeekStreamFailure(
            event = "close",
            payload = payload("click_behavior" to "none", "finish_reason" to "rate_limit_reached"),
        )
        assertTrue(failure?.rateLimited == true)
    }

    @Test
    fun `close frame after a normal reply is not an error`() {
        assertNull(deepSeekStreamFailure(event = "close", payload = payload("click_behavior" to "none")))
    }

    @Test
    fun `non zero code is an error`() {
        val failure = deepSeekStreamFailure(
            event = "",
            payload = payload("code" to "40003", "msg" to "invalid token"),
        )
        assertEquals("invalid token", failure?.message)
    }

    @Test
    fun `error event with plain text payload is an error`() {
        val failure = deepSeekStreamFailure(event = "error", payload = JsonPrimitive("boom"))
        assertEquals("boom", failure?.message)
    }

    @Test
    fun `muted account outside the stream is reported`() {
        val failure = deepSeekNonSseMessage(
            """{"data":{"biz_code":5,"biz_msg":"user is muted","mute_until":1796000000}}""",
            Json,
        )
        assertTrue(failure?.message?.contains("muted") == true)
        assertEquals(5, failure?.code)
    }

    @Test
    fun `plain json error outside the stream keeps its message`() {
        val failure = deepSeekNonSseMessage("""{"code":40003,"msg":"invalid token"}""", Json)
        assertEquals("invalid token", failure?.message)
        assertEquals(40003, failure?.code)
    }

    @Test
    fun `muted account is flagged as rate limited`() {
        val failure = deepSeekNonSseMessage(
            """{"data":{"biz_code":5,"biz_msg":"user is muted","mute_until":1796000000}}""",
            Json,
        )
        assertTrue(failure?.rateLimited == true)
    }

    @Test
    fun `plain auth error outside the stream is not rate limited`() {
        val failure = deepSeekNonSseMessage("""{"code":40003,"msg":"invalid token"}""", Json)
        assertFalse(failure?.rateLimited == true)
    }

    @Test
    fun `unparseable body is not turned into a message`() {
        assertNull(deepSeekNonSseMessage("<html>gateway</html>", Json))
    }

    @Test
    fun `expired login token is treated as an auth failure`() {
        assertTrue(DeepSeekApiException(200, message = "INVALID_TOKEN").isDeepSeekAuthFailure())
        assertTrue(DeepSeekApiException(200, 40003, "invalid token").isDeepSeekAuthFailure())
        assertTrue(DeepSeekApiException(200, message = "Token expired").isDeepSeekAuthFailure())
        assertTrue(DeepSeekApiException(401, message = "unauthorized").isDeepSeekAuthFailure())
        assertTrue(DeepSeekApiException(403, message = "forbidden").isDeepSeekAuthFailure())
        assertTrue(DeepSeekApiException(200, message = "Login required").isDeepSeekAuthFailure())
    }

    @Test
    fun `other failures are not treated as auth failures`() {
        assertFalse(DeepSeekApiException(200, 5, "user is muted").isDeepSeekAuthFailure())
        assertFalse(DeepSeekApiException(200, 40003, "request failed").isDeepSeekAuthFailure())
        assertFalse(DeepSeekApiException(400, message = "invalid model").isDeepSeekAuthFailure())
        assertFalse(IllegalStateException("INVALID_TOKEN").isDeepSeekAuthFailure())
    }

    @Test
    fun `authorization failed wording is treated as an auth failure`() {
        assertTrue(DeepSeekApiException(200, 40003, "Authorization Failed").isDeepSeekAuthFailure())
    }

    @Test
    fun `surfaced auth error carries no upstream parenthesis`() {
        val error = deepSeekAuthError()
        assertTrue(error.isAuthError())
        assertFalse(error.message.orEmpty().contains("("))
    }
}
