package me.rerere.rikkahub.data.deepseek

/** DeepSeek 网页接口能接受的两种凭证：换来的 access token，或登录时拿到的原始 userToken */
internal enum class DeepSeekAuthMode { EXCHANGED, RAW }

/**
 * 一轮对话里的鉴权重试顺序。
 *
 * 先按上次成功过的方式请求；失败后强制刷新一次 access token（它每小时过期）；
 * 还失败就退回登录时的原始 userToken。几步都过不了，才认定账号真的失效。
 */
internal class DeepSeekAuthPlan(preferred: DeepSeekAuthMode = DeepSeekAuthMode.EXCHANGED) {
    private val steps: List<Step> = if (preferred == DeepSeekAuthMode.EXCHANGED) {
        listOf(
            Step(DeepSeekAuthMode.EXCHANGED, forceRefresh = false),
            Step(DeepSeekAuthMode.EXCHANGED, forceRefresh = true),
            Step(DeepSeekAuthMode.RAW, forceRefresh = false),
        )
    } else {
        listOf(
            Step(DeepSeekAuthMode.RAW, forceRefresh = false),
            Step(DeepSeekAuthMode.EXCHANGED, forceRefresh = true),
        )
    }

    val size: Int get() = steps.size

    fun step(index: Int): Step = steps[index.coerceIn(0, steps.lastIndex)]

    data class Step(val mode: DeepSeekAuthMode, val forceRefresh: Boolean)
}

/** 重新校验原始登录凭证的结果 */
internal enum class DeepSeekLoginState { USABLE, EXPIRED, UNKNOWN }

/**
 * 只有明确的登录错误才算凭证过期。超时、断网、WAF 的裸 403 都只能算未知：
 * 拿它判账号失效，一次网络抖动就会让用户被迫重新登录。
 */
internal fun loginStateOf(result: Result<DeepSeekProfile>): DeepSeekLoginState = result.fold(
    onSuccess = { DeepSeekLoginState.USABLE },
    onFailure = { error ->
        if (error is DeepSeekApiException && error.isAuthError()) {
            DeepSeekLoginState.EXPIRED
        } else {
            DeepSeekLoginState.UNKNOWN
        }
    },
)

/**
 * 本次发送可以试的账号：启用、且本轮还没失败过的。
 * 被判失效的排在后面，只有没有别的账号时才拿它再试一次 —— 失效是提示，不是永久封禁。
 */
internal fun deepSeekCandidates(
    accounts: List<DeepSeekAccount>,
    exclude: Set<String> = emptySet(),
): List<DeepSeekAccount> {
    val enabled = accounts.filter { it.enabled && it.id !in exclude }
    val healthy = enabled.filter { it.status != DeepSeekTokenStatus.INVALID }
    return healthy.ifEmpty { enabled }
}
