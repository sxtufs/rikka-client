package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * chat.deepseek.com 前面挡着 AWS WAF：没有 aws-waf-token cookie 时，服务器返回 202 和一张空白页，
 * 由 challenge.js 算完题再刷新。WebView 里这一页既没有标题也没有正文，onPageFinished 却照样回调，
 * 界面上就只剩一片白屏。这里把页面探测的结果解析出来，用来判断是继续等挑战还是重新加载。
 */
data class DeepSeekPageState(
    val token: String = "",
    val title: String = "",
    val textLength: Int = 0,
    val wafChallenge: Boolean = false,
    val loginForm: Boolean = false,
) {
    val isBlank: Boolean get() = title.isEmpty() && textLength == 0

    /** 页面还停在 WAF 挑战页或什么都没渲染出来：内容不可用，要等一会儿或者重新加载。 */
    val needsReload: Boolean get() = wafChallenge || isBlank

    /** AWS WAF 的 "Human Verification" 关卡：页面有 DOM，但控件画不出来时就是一片白。 */
    val humanCheck: Boolean
        get() = wafChallenge || title.contains("human", true) || title.contains("verif", true)
}

object DeepSeekPageProbe {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(rawJavascriptResult: String?): DeepSeekPageState {
        val payload = DeepSeekSignInToken.unwrapJavascriptString(rawJavascriptResult)
        if (payload.isBlank()) return DeepSeekPageState()
        val element = runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: return DeepSeekPageState()
        val obj = element as? JsonObject ?: return DeepSeekPageState()
        return DeepSeekPageState(
            token = obj.string("token"),
            title = obj.string("title"),
            textLength = obj["text"]?.jsonPrimitive?.intOrNull ?: 0,
            wafChallenge = obj["waf"]?.jsonPrimitive?.booleanOrNull ?: false,
            loginForm = obj["form"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    private fun JsonObject.string(key: String): String =
        this[key]?.jsonPrimitive?.content.orEmpty()

    /** 一次取回令牌和页面状态，省掉多次 evaluateJavascript 往返。 */
    const val SCRIPT: String =
        "(function(){try{var t=window.localStorage.getItem('userToken')||'';" +
            "var h=document.documentElement?document.documentElement.outerHTML:'';" +
            "return JSON.stringify({token:t,title:document.title||''," +
            "text:document.body?document.body.innerText.trim().length:0," +
            "waf:h.indexOf('awsWafCookieDomainList')>=0," +
            "form:!!document.querySelector('input[type=password],input[name=email],input[type=tel]')});" +
            "}catch(e){return ''}})()"
}
