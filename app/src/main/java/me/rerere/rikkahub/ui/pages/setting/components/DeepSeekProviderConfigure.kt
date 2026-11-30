package me.rerere.rikkahub.ui.pages.setting.components

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.deepseek.DeepSeekAccount
import me.rerere.rikkahub.data.deepseek.DeepSeekAccountRepository
import me.rerere.rikkahub.data.deepseek.DeepSeekSignInToken
import me.rerere.rikkahub.data.deepseek.DeepSeekTokenStatus
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

private const val DEEPSEEK_WEB_URL = "https://chat.deepseek.com"

@Composable
fun DeepSeekProviderConfigure(
    provider: ProviderSetting.DeepSeekWeb,
    onEdit: (ProviderSetting.DeepSeekWeb) -> Unit,
) {
    val repository = koinInject<DeepSeekAccountRepository>()
    val state by repository.state.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var showSignIn by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.deepseek_provider_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.accounts.isEmpty()) {
            Text(
                text = stringResource(R.string.deepseek_accounts_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        state.accounts.forEach { account ->
            DeepSeekAccountCard(
                account = account,
                onEnabledChange = { enabled ->
                    scope.launch { repository.setEnabled(account.id, enabled) }
                },
                onRefresh = {
                    scope.launch {
                        runCatching { repository.refresh(account.id) }
                            .onSuccess { toaster.show("OK", type = ToastType.Success) }
                            .onFailure {
                                toaster.show(
                                    it.message ?: "Failed to refresh account",
                                    type = ToastType.Error,
                                )
                            }
                    }
                },
                onRemove = {
                    scope.launch { repository.remove(account.id) }
                },
            )
        }

        Button(
            onClick = { showSignIn = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.deepseek_sign_in))
        }
    }

    if (showSignIn) {
        DeepSeekSignInDialog(
            onDismiss = { showSignIn = false },
            onToken = { token, cookie ->
                showSignIn = false
                scope.launch {
                    runCatching { repository.signIn(token, cookie) }
                        .onSuccess { account ->
                            toaster.show(
                                "Signed in as ${account.displayName}",
                                type = ToastType.Success,
                            )
                        }
                        .onFailure {
                            toaster.show(
                                it.message ?: "DeepSeek sign-in failed",
                                type = ToastType.Error,
                            )
                        }
                }
            },
        )
    }
}

@Composable
private fun DeepSeekAccountCard(
    account: DeepSeekAccount,
    onEnabledChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = account.displayName,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (account.email.isNotBlank() && account.email != account.name) {
                        Text(
                            text = account.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(checked = account.enabled, onCheckedChange = onEnabledChange)
            }
            if (account.status == DeepSeekTokenStatus.INVALID) {
                Text(
                    text = stringResource(R.string.deepseek_account_invalid),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.deepseek_remove))
                }
                OutlinedButton(onClick = onRefresh) {
                    Text(stringResource(R.string.deepseek_refresh))
                }
            }
        }
    }
}

/**
 * chat.deepseek.com 没有对第三方客户端开放的 OAuth（Gemini/Codex 用系统浏览器加本机回环回调，
 * Grok 用设备码），所以只能在应用内的 WebView 里完成网页登录。登录后从页面的 localStorage
 * 读取 userToken，再连同会话 cookie 一起保存。
 */
@Composable
private fun DeepSeekSignInDialog(
    onDismiss: () -> Unit,
    onToken: (token: String, cookie: String) -> Unit,
) {
    val webViewHolder = remember { DeepSeekWebViewHolder() }
    var progress by remember { mutableIntStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var captured by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { webViewHolder.view?.destroy() }
    }

    LaunchedEffect(Unit) {
        while (!captured) {
            delay(1000)
            val view = webViewHolder.view ?: continue
            view.evaluateJavascript(DEEPSEEK_USER_TOKEN_SCRIPT) { raw ->
                val token = DeepSeekSignInToken.extract(raw)
                if (!captured && token.isNotEmpty()) {
                    captured = true
                    val cookie = DeepSeekSignInToken.cookieHeader(
                        CookieManager.getInstance().getCookie(DEEPSEEK_WEB_URL),
                    )
                    onToken(token, cookie)
                }
            }
        }
    }

    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.deepseek_sign_in),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.cancel),
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.deepseek_sign_in_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (pageError == null && progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                ) {
                    AndroidView(
                        factory = { context ->
                            createDeepSeekWebView(
                                context = context,
                                onProgress = { progress = it },
                                onRuntimeError = { pageError = it },
                            ).also { view ->
                                webViewHolder.view = view
                                view.loadUrl(DEEPSEEK_WEB_URL)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    val error = pageError
                    if (error != null) {
                        Card(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = error,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                TextButton(
                                    onClick = {
                                        pageError = null
                                        progress = 0
                                        webViewHolder.view?.loadUrl(DEEPSEEK_WEB_URL)
                                    },
                                ) {
                                    Text("Retry")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private class DeepSeekWebViewHolder {
    var view: WebView? = null
}

private const val DEEPSEEK_USER_TOKEN_SCRIPT =
    "(function(){try{return window.localStorage.getItem('userToken')||''}catch(e){return ''}})()"

/**
 * 用应用内默认的 WebView 配置打开登录页：不伪造 UA（伪造的桌面 UA 和真实渲染引擎不一致时，
 * 页面的浏览器检测会直接不渲染），允许第三方 cookie，并把加载失败暴露到界面上而不是只留一片白屏。
 */
@SuppressLint("SetJavaScriptEnabled")
private fun createDeepSeekWebView(
    context: Context,
    onProgress: (Int) -> Unit,
    onRuntimeError: (String) -> Unit,
): WebView {
    CookieManager.getInstance().setAcceptCookie(true)
    return WebView(context).apply {
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadsImagesAutomatically = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.allowFileAccess = false
        settings.allowContentAccess = false

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgress(newProgress)
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                onProgress(100)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    onRuntimeError(
                        error?.description?.toString()?.takeIf { it.isNotBlank() }
                            ?: "Could not load chat.deepseek.com",
                    )
                }
            }
        }
    }
}
