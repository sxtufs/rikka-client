package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.Serializable

@Serializable
enum class DeepSeekTokenStatus {
    UNKNOWN,
    AVAILABLE,
    INVALID,
}

@Serializable
data class DeepSeekAccount(
    val id: String,
    val userId: String = "",
    val name: String = "",
    val email: String = "",
    val token: String = "",
    /** 网页登录的会话 cookie，DeepSeek 的 WAF 会校验它和 userToken 是否配套 */
    val cookie: String = "",
    val enabled: Boolean = true,
    val status: DeepSeekTokenStatus = DeepSeekTokenStatus.UNKNOWN,
    val lastUsedAt: Long? = null,
) {
    val displayName: String
        get() = name.ifBlank { email.ifBlank { id } }

    fun masked(): DeepSeekAccount = copy(token = "***")
}

@Serializable
data class DeepSeekAccountState(
    val accounts: List<DeepSeekAccount> = emptyList(),
    val nextAccountIndex: Int = 0,
)

data class DeepSeekProfile(
    val userId: String,
    val name: String,
    val email: String,
)
