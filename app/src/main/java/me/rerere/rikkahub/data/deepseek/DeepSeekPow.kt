package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * chat.deepseek.com 的接口在每次调用对话接口前都会下发一个工作量证明挑战。
 * 客户端需要在自己的答案上计算 [DeepSeekPow] 哈希，并把难度范围内的答案提交回去。
 */
@Serializable
data class DeepSeekPowChallenge(
    val algorithm: String = "",
    val challenge: String = "",
    val salt: String = "",
    @SerialName("expire_at") val expireAt: Long = 0,
    val difficulty: Long = 0,
    val signature: String = "",
    @SerialName("target_path") val targetPath: String = "",
    val answer: Long? = null,
) {
    /** 答案前缀，挑战的哈希就是对 `salt_expireAt_answer` 计算的 */
    internal fun answerPrefix(): String = "${salt}_${expireAt}_"
}

/**
 * DeepSeekHashV1：与标准 SHA3-256 相同的 Keccak 海绵结构，但只执行 24 轮置换中的第 1..23 轮
 * （跳过第 0 轮，即 RC[0]）。服务端在 [DeepSeekPowChallenge.difficulty] 范围内随机挑选答案，
 * 客户端暴力枚举找到 `hash(prefix + answer) == challenge` 的那个答案。
 */
internal object DeepSeekPow {
    fun sha3Hex(input: ByteArray): String = hash(input, ROUNDS_STANDARD).toHex()

    fun deepSeekHashHex(input: ByteArray): String = hash(input, ROUNDS_DEEPSEEK).toHex()

    fun solve(challenge: DeepSeekPowChallenge): Long {
        require(challenge.algorithm.isEmpty() || challenge.algorithm == ALGORITHM) {
            "Unsupported DeepSeek pow algorithm: ${challenge.algorithm}"
        }
        val prefix = challenge.answerPrefix()
        val expected = challenge.challenge.lowercase()
        require(expected.isNotEmpty() && challenge.difficulty > 0) { "Invalid DeepSeek pow challenge" }
        for (answer in 0 until challenge.difficulty) {
            if (deepSeekHashHex((prefix + answer).encodeToByteArray()) == expected) {
                return answer
            }
        }
        error("DeepSeek pow challenge has no solution below difficulty ${challenge.difficulty}")
    }

    private const val ALGORITHM = "DeepSeekHashV1"
    private const val RATE = 136
    private val ROUNDS_STANDARD = 0 until 24
    private val ROUNDS_DEEPSEEK = 1 until 24

    private fun hash(input: ByteArray, rounds: IntRange): ByteArray {
        val paddedSize = ((input.size + 1 + RATE - 1) / RATE) * RATE
        val padded = ByteArray(paddedSize)
        input.copyInto(padded)
        padded[input.size] = 0x06
        padded[paddedSize - 1] = (padded[paddedSize - 1].toInt() or 0x80).toByte()

        val state = LongArray(25)
        for (offset in 0 until paddedSize step RATE) {
            for (i in 0 until RATE) {
                val lane = i ushr 3
                val shift = (i and 7) * 8
                state[lane] = state[lane] xor ((padded[offset + i].toLong() and 0xff) shl shift)
            }
            keccakF(state, rounds)
        }

        val out = ByteArray(32)
        for (i in 0 until 32) {
            val lane = i ushr 3
            val shift = (i and 7) * 8
            out[i] = ((state[lane] ushr shift) and 0xff).toByte()
        }
        return out
    }

    private fun keccakF(state: LongArray, rounds: IntRange) {
        val bc = LongArray(5)
        for (round in rounds) {
            for (i in 0..4) {
                bc[i] = state[i] xor state[i + 5] xor state[i + 10] xor state[i + 15] xor state[i + 20]
            }
            for (i in 0..4) {
                val t = bc[(i + 4) % 5] xor ((bc[(i + 1) % 5] shl 1) or (bc[(i + 1) % 5] ushr 63))
                for (j in 0..24 step 5) {
                    state[j + i] = state[j + i] xor t
                }
            }
            var t = state[1]
            for (i in 0 until 24) {
                val j = PILN[i]
                val tmp = state[j]
                state[j] = (t shl ROTC[i]) or (t ushr (64 - ROTC[i]))
                t = tmp
            }
            for (j in 0..24 step 5) {
                for (i in 0..4) bc[i] = state[j + i]
                for (i in 0..4) state[j + i] = state[j + i] xor (bc[(i + 1) % 5].inv() and bc[(i + 2) % 5])
            }
            state[0] = state[0] xor RC[round].toLong()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private val ROTC =
        intArrayOf(1, 3, 6, 10, 15, 21, 28, 36, 45, 55, 2, 14, 27, 41, 56, 8, 25, 43, 62, 18, 39, 61, 20, 44)

    private val PILN = intArrayOf(10, 7, 11, 17, 18, 3, 5, 16, 8, 21, 24, 4, 15, 23, 19, 13, 12, 2, 20, 14, 22, 9, 6, 1)

    private val RC = longArrayOf(
        0x0000000000000001L, 0x0000000000008082uL.toLong(), 0x800000000000808AuL.toLong(),
        0x8000000080008000uL.toLong(), 0x000000000000808BL, 0x0000000080000001L,
        0x8000000080008081uL.toLong(), 0x8000000000008009uL.toLong(), 0x000000000000008AL,
        0x0000000000000088L, 0x0000000080008009L, 0x000000008000000AL, 0x000000008000808BL,
        0x800000000000008BuL.toLong(), 0x8000000000008089uL.toLong(), 0x8000000000008003uL.toLong(),
        0x8000000000008002uL.toLong(), 0x8000000000000080uL.toLong(), 0x000000000000800AL,
        0x800000008000000AuL.toLong(), 0x8000000080008081uL.toLong(), 0x8000000000008080uL.toLong(),
        0x0000000080000001L, 0x8000000080008008uL.toLong(),
    )
}
