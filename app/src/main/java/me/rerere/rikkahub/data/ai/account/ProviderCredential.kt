package me.rerere.rikkahub.data.ai.account

import me.rerere.ai.provider.ProviderSetting

/**
 * Preserve credentials managed outside the provider editing UI when saving provider settings.
 */
fun ProviderSetting.preserveCredential(latest: ProviderSetting): ProviderSetting = when {
    this is ProviderSetting.ChatGPT && latest is ProviderSetting.ChatGPT ->
        copy(credential = latest.credential, registration = latest.registration)

    this is ProviderSetting.Account && latest is ProviderSetting.Account ->
        withCredential(latest.credential)

    else -> this
}
