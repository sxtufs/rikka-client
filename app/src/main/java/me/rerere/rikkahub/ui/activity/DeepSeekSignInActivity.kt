@file:Suppress("SetJavaScriptEnabled")

package me.rerere.rikkahub.ui.activity

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.deepseek.DeepSeekPageProbe
import me.rerere.rikkahub.data.deepseek.DeepSeekSignInToken

/**
 * chat.deepseek.com 没有 OAuth 回调，登录令牌只存在网页的 localStorage 里，
 * 所以只能自己开一个全屏 WebView 登录页：登录成功后读出 `userToken` 和会话 cookie，
 * 通过 setResult 交回设置页。页面配置与能正常登录的第三方客户端保持一致。
 */
class DeepSeekSignInActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var status: TextView? = null
    private var progress: ProgressBar? = null
    private var saved = false
    private var sawLoginForm = false
    private var baselineToken = ""

    private val poller = object : Runnable {
        override fun run() {
            if (saved) return
            readToken()
            if (!saved) handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val web = webView
                if (web != null && web.canGoBack()) {
                    web.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt())
        }
        bar.addView(
            TextView(this).apply {
                text = getString(R.string.deepseek_sign_in)
                textSize = 18f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        bar.addView(
            TextView(this).apply {
                text = getString(R.string.deepseek_refresh)
                textSize = 14f
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                setOnClickListener {
                    status?.text = getString(R.string.deepseek_sign_in_checking)
                    webView?.reload()
                }
            },
        )
        bar.addView(
            TextView(this).apply {
                text = "✕"
                textSize = 20f
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                setOnClickListener { finish() }
            },
        )
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
        }
        status = TextView(this).apply {
            text = getString(R.string.deepseek_sign_in_checking)
            textSize = 13f
            setPadding((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), (8 * density).toInt())
        }

        val web = WebView(this)
        webView = web

        root.addView(bar)
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (2 * density).toInt()))
        root.addView(status)
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        // 账号被移除后再次登录时，WebView 里还留着上一次的会话，网页会直接进旧账号。
        // 每次打开登录页前先清掉 DeepSeek 的 cookie 和网页存储，保证从登录表单开始。
        CookieManager.getInstance().let { manager ->
            DeepSeekSignInToken.cookieNames(manager.getCookie(COOKIE_URL)).forEach { name ->
                manager.setCookie(COOKIE_URL, "$name=; Max-Age=0; Path=/")
                manager.setCookie(COOKIE_URL, "$name=; Max-Age=0; Path=/; Domain=.deepseek.com")
            }
            manager.flush()
        }
        WebStorage.getInstance().deleteAllData()

        val settings: WebSettings = web.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.userAgentString = USER_AGENT

        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                progress?.visibility = ProgressBar.GONE
                readToken()
            }
        }

        Log.d(TAG, "opening $SIGN_IN_URL with UA $USER_AGENT")
        web.loadUrl(SIGN_IN_URL)
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed(poller, POLL_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poller)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }

    private fun readToken() {
        val web = webView ?: return
        if (saved) return
        web.evaluateJavascript(DeepSeekPageProbe.SCRIPT) { raw ->
            if (saved) return@evaluateJavascript
            val state = DeepSeekPageProbe.parse(raw)
            if (state.loginForm) {
                // Record what the page held before the user signed in, so a token left over from an
                // earlier attempt can never be mistaken for a fresh login.
                sawLoginForm = true
                if (baselineToken.isEmpty()) baselineToken = state.token
            }
            Log.d(
                TAG,
                "probe form=${state.loginForm} href=${state.href} token=${state.token.length} " +
                    "blank=${state.isBlank} human=${state.humanCheck}",
            )
            if (state.acceptsToken(sawLoginForm, baselineToken)) {
                finishWithToken(state.token)
                return@evaluateJavascript
            }
            status?.text = when {
                state.humanCheck -> getString(R.string.deepseek_sign_in_human_check)
                state.isBlank -> getString(R.string.deepseek_sign_in_checking)
                else -> null
            }
            status?.visibility = if (status?.text.isNullOrEmpty()) TextView.GONE else TextView.VISIBLE
        }
    }

    private fun finishWithToken(token: String) {
        saved = true
        handler.removeCallbacks(poller)
        CookieManager.getInstance().flush()
        val cookie = CookieManager.getInstance().getCookie(COOKIE_URL)
        setResult(
            RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_COOKIE, DeepSeekSignInToken.cookieHeader(cookie))
            },
        )
        finish()
    }

    companion object {
        private const val TAG = "DeepSeekSignIn"
        private const val SIGN_IN_URL = "https://chat.deepseek.com/sign_in"
        private const val COOKIE_URL = "https://chat.deepseek.com"
        private const val POLL_INTERVAL_MS = 1500L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        const val EXTRA_TOKEN = "deepseek_token"
        const val EXTRA_COOKIE = "deepseek_cookie"

        fun intent(context: Context): Intent = Intent(context, DeepSeekSignInActivity::class.java)
    }
}
