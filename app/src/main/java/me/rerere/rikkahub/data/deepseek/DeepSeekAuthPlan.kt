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
