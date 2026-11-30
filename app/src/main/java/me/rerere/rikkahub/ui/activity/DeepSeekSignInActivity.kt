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
        clearStaleSession()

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

    @Deprecated("WebView provides its own back navigation")
    override fun onBackPressed() {
        val web = webView
        if (web != null && web.canGoBack()) {
            web.goBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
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
            val token = state.token.ifBlank { DeepSeekSignInToken.extract(raw) }
            // A token left in localStorage from an earlier, expired session would be invalid;
            // only accept it once the page has moved past the sign-in form.
            if (token.isNotBlank() && !state.humanCheck && !state.loginForm) {
                finishWithToken(token)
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

    private fun clearStaleSession() {
        WebStorage.getInstance().deleteAllData()
        val cookies = CookieManager.getInstance().getCookie(COOKIE_URL).orEmpty()
        cookies.split(';').forEach { entry ->
            val name = entry.substringBefore('=').trim()
            if (name.isNotEmpty()) {
                CookieManager.getInstance().setCookie(
                    COOKIE_URL,
                    "$name=; Max-Age=0; Path=/",
                )
            }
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
