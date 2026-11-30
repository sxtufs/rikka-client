package me.rerere.rikkahub.data.deepseek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekPowTest {
    @Test
    fun `sha3Hex matches published SHA3-256 vectors`() {
        assertEquals(
            "a7ffc6f8bf1ed76651c14756a061d662f580ff4de43b49fa82d80a4b80f8434a",
            DeepSeekPow.sha3Hex(ByteArray(0)),
        )
        assertEquals(
            "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532",
            DeepSeekPow.sha3Hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "cce34485baf2bf2aca99b94833892a4f52896d3d153f7b840cc4f9fe695f1387",
            DeepSeekPow.sha3Hex("a".repeat(200).encodeToByteArray()),
        )
    }

    @Test
    fun `solve recovers the answer for a generated challenge`() {
        val salt = "salt"
        val expireAt = 1_700_000_000L
        val answer = 12L
        val challenge = DeepSeekPowChallenge(
            algorithm = "DeepSeekHashV1",
            challenge = DeepSeekPow.deepSeekHashHex("${salt}_${expireAt}_$answer".encodeToByteArray()),
            salt = salt,
            expireAt = expireAt,
            difficulty = 1_000,
            targetPath = "/api/v0/chat/completion",
        )

        assertEquals(answer, DeepSeekPow.solve(challenge))
    }

    @Test
    fun `solve reports an unsolvable challenge instead of returning a wrong answer`() {
        val challenge = DeepSeekPowChallenge(
            algorithm = "DeepSeekHashV1",
            challenge = "00".repeat(32),
            salt = "salt",
            expireAt = 1L,
            difficulty = 8,
        )

        val failure = runCatching { DeepSeekPow.solve(challenge) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }
}
