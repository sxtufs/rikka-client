package me.rerere.rikkahub.ui.pages.setting.components

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.deepseek.DeepSeekAccount
import me.rerere.rikkahub.data.deepseek.DeepSeekAccountRepository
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
 * chat.deepseek.com 没有对第三方开放的 OAuth，所以这里用 WebView 打开网页登录页，
 * 登录成功后从页面的 localStorage 读取 userToken，并连同会话 cookie 一起保存。
 * 读不到时也可以手动粘贴 userToken。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DeepSeekSignInDialog(
    onDismiss: () -> Unit,
    onToken: (token: String, cookie: String) -> Unit,
) {
    val context = LocalContext.current
    var manualToken by remember { mutableStateOf("") }
    var captured by remember { mutableStateOf(false) }
    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
            webViewClient = WebViewClient()
            loadUrl(DEEPSEEK_WEB_URL)
        }
    }

    LaunchedEffect(webView) {
        while (!captured) {
            delay(1500)
            webView.evaluateJavascript(
                "(function(){try{return window.localStorage.getItem('userToken')||''}catch(e){return ''}})()",
            ) { raw ->
                val token = parseJavascriptString(raw)
                if (!captured && token.isNotEmpty()) {
                    captured = true
                    val cookie = CookieManager.getInstance()
                        .getCookie(DEEPSEEK_WEB_URL)
                        .orEmpty()
                        .split(';')
                        .map { it.trim() }
                        .filter { it.startsWith("ds_session_id=") || it.startsWith("smidV2=") }
                        .joinToString("; ")
                    onToken(token, cookie)
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.deepseek_sign_in)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.deepseek_sign_in_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AndroidView(
                    factory = { webView },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp),
                )
                OutlinedTextField(
                    value = manualToken,
                    onValueChange = { manualToken = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.deepseek_manual_token)) },
                    singleLine = true,
                )
                if (manualToken.isNotEmpty()) {
                    Button(
                        onClick = { onToken(manualToken, CookieManager.getInstance().getCookie(DEEPSEEK_WEB_URL).orEmpty()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.deepseek_use_token))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/** evaluateJavascript 返回的是 JSON 字符串字面量，这里取出真实值 */
private fun parseJavascriptString(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "null") return ""
    return runCatching {
        (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content.orEmpty()
    }.getOrDefault("")
}
