package me.rerere.rikkahub.data.deepseek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekAuthPlanTest {
    @Test
    fun `exchanged token is refreshed before falling back to the raw userToken`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.EXCHANGED)

        assertEquals(3, plan.size)
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, false), plan.step(0))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(1))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(2))
    }

    @Test
    fun `raw userToken is tried first once it has proved to work`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.RAW)

        assertEquals(2, plan.size)
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(0))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(1))
    }

    @Test
    fun `step index outside the plan clamps to a real attempt`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.RAW)

        assertEquals(plan.step(1), plan.step(5))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(-1))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(5))
    }

    @Test
    fun `a bare 403 from the WAF is not treated as a dead login`() {
        assertFalse(DeepSeekApiException(httpStatus = 403, code = 0, message = "Forbidden").isAuthError())
    }

    @Test
    fun `a 403 carrying a DeepSeek auth code is a dead login`() {
        assertEquals(
            true,
            DeepSeekApiException(httpStatus = 403, code = 40003, message = "Authorization Failed").isAuthError(),
        )
        assertEquals(true, DeepSeekApiException(httpStatus = 401, code = 0, message = "Unauthorized").isAuthError())
    }

    @Test
    fun `a successful profile check proves the login is usable`() {
        val result = Result.success(DeepSeekProfile(userId = "u1", name = "Rikka", email = "a@b.c"))

        assertEquals(DeepSeekLoginState.USABLE, loginStateOf(result))
    }

    @Test
    fun `only a definite auth error expires the login`() {
        val expired = Result.failure<DeepSeekProfile>(
            DeepSeekApiException(httpStatus = 401, code = 40003, message = "Authorization Failed")
        )
        assertEquals(DeepSeekLoginState.EXPIRED, loginStateOf(expired))
    }

    @Test
    fun `a timeout or a bare WAF 403 leaves the login unknown, not expired`() {
        val timeout = Result.failure<DeepSeekProfile>(java.io.IOException("timeout"))
        val waf = Result.failure<DeepSeekProfile>(
            DeepSeekApiException(httpStatus = 403, code = 0, message = "Forbidden")
        )

        assertEquals(DeepSeekLoginState.UNKNOWN, loginStateOf(timeout))
        assertEquals(DeepSeekLoginState.UNKNOWN, loginStateOf(waf))
    }

    @Test
    fun `sending skips accounts a previous attempt failed on`() {
        val accounts = listOf(
            account("a", DeepSeekTokenStatus.AVAILABLE),
            account("b", DeepSeekTokenStatus.AVAILABLE),
        )

        assertEquals(listOf("a"), deepSeekCandidates(accounts, exclude = setOf("b")).map { it.id })
    }

    @Test
    fun `an account marked invalid stays usable as a last resort`() {
        val accounts = listOf(
            account("dead", DeepSeekTokenStatus.INVALID),
            account("off", DeepSeekTokenStatus.AVAILABLE, enabled = false),
        )

        assertEquals(listOf("dead"), deepSeekCandidates(accounts).map { it.id })
    }

    @Test
    fun `healthy accounts come before one marked invalid`() {
        val accounts = listOf(
            account("dead", DeepSeekTokenStatus.INVALID),
            account("ok", DeepSeekTokenStatus.AVAILABLE),
        )

        assertEquals(listOf("ok"), deepSeekCandidates(accounts).map { it.id })
    }

    @Test
    fun `an account in rate limit cooldown steps aside for a ready one`() {
        val now = 1_000_000L
        val accounts = listOf(
            account("cool", DeepSeekTokenStatus.AVAILABLE).copy(cooldownUntil = now + 30_000),
            account("ready", DeepSeekTokenStatus.AVAILABLE),
        )

        assertEquals(listOf("ready"), deepSeekCandidates(accounts, now = now).map { it.id })
    }

    @Test
    fun `accounts still usable once every cooldown has run out`() {
        val now = 1_000_000L
        val accounts = listOf(
            account("cool", DeepSeekTokenStatus.AVAILABLE).copy(cooldownUntil = now - 1),
        )

        assertEquals(listOf("cool"), deepSeekCandidates(accounts, now = now).map { it.id })
    }

    @Test
    fun `all accounts cooling down still get one attempt`() {
        val now = 1_000_000L
        val accounts = listOf(
            account("a", DeepSeekTokenStatus.AVAILABLE).copy(cooldownUntil = now + 30_000),
            account("b", DeepSeekTokenStatus.AVAILABLE).copy(cooldownUntil = now + 10_000),
        )

        assertEquals(listOf("a", "b"), deepSeekCandidates(accounts, now = now).map { it.id })
    }

    @Test
    fun `rate limit error says how long to wait`() {
        val now = 1_000_000L
        val error = deepSeekRateLimitError(until = now + 42_000, now = now)

        assertTrue(error.rateLimited)
        assertTrue(error.message!!.contains("Try again in 42s"))
        // 不是登录问题，不能被当成失效凭证
        assertFalse(error.isAuthError())
    }

    @Test
    fun `rate limit error without a cooldown still gives advice`() {
        val error = deepSeekRateLimitError(until = null)

        assertTrue(error.rateLimited)
        assertTrue(error.message!!.contains("rate limiting"))
    }

    private fun account(
        id: String,
        status: DeepSeekTokenStatus,
        enabled: Boolean = true,
    ) = DeepSeekAccount(id = id, enabled = enabled, status = status)
}
