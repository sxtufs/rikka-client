package me.rerere.rikkahub.ui.pages.setting.components

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.deepseek.DeepSeekAccount
import me.rerere.rikkahub.data.deepseek.DeepSeekAccountRepository
import me.rerere.rikkahub.data.deepseek.DeepSeekTokenStatus
import me.rerere.rikkahub.ui.activity.DeepSeekSignInActivity
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

@Composable
fun DeepSeekProviderConfigure(
    provider: ProviderSetting.DeepSeekWeb,
    onEdit: (ProviderSetting.DeepSeekWeb) -> Unit,
) {
    val repository = koinInject<DeepSeekAccountRepository>()
    val state by repository.state.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val signIn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val token = result.data?.getStringExtra(DeepSeekSignInActivity.EXTRA_TOKEN).orEmpty()
            val cookie = result.data?.getStringExtra(DeepSeekSignInActivity.EXTRA_COOKIE).orEmpty()
            if (token.isNotBlank()) {
                scope.launch {
                    runCatching { repository.signIn(token, cookie) }
                        .onSuccess { account ->
                            toaster.show("Signed in as ${account.displayName}", type = ToastType.Success)
                        }
                        .onFailure {
                            toaster.show(it.message ?: "DeepSeek sign-in failed", type = ToastType.Error)
                        }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = provider.name,
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.deepseek_provider_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = { signIn.launch(DeepSeekSignInActivity.intent(context)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.deepseek_sign_in))
        }
        val canEnable = state.accounts.any { it.enabled && it.status != DeepSeekTokenStatus.INVALID }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.deepseek_enable),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = if (canEnable) {
                        stringResource(R.string.deepseek_round_robin_description)
                    } else {
                        stringResource(R.string.deepseek_sign_in_required)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = { onEdit(provider.copy(enabled = it)) },
                enabled = provider.enabled || canEnable,
            )
        }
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
                                toaster.show(it.message ?: "Failed to refresh account", type = ToastType.Error)
                            }
                    }
                },
                onRemove = { scope.launch { repository.remove(account.id) } },
            )
        }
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
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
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
                    Text(text = account.displayName, style = MaterialTheme.typography.titleSmall)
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
                TextButton(onClick = onRemove) { Text(stringResource(R.string.deepseek_remove)) }
                OutlinedButton(onClick = onRefresh) { Text(stringResource(R.string.deepseek_refresh)) }
            }
        }
    }
}
