package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/**
 * DeepSeek 网页版提供商已从代码里删掉。存下来的 `"type":"deepseek_web"` 条目再也反序列化不出来，
 * 留着会让整个提供商列表读取失败，所以升级时先把这个类型的条目剔除。
 */
class PreferenceStoreV6Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 6
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()

        prefs[SettingsStore.PROVIDERS]?.let { json ->
            prefs[SettingsStore.PROVIDERS] = removeProvidersOfType(json, REMOVED_PROVIDER_TYPE)
        }

        prefs[SettingsStore.VERSION] = 6
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

/** 从提供商列表 JSON 里剔除指定 `type` 的条目；解析不了就原样返回，交给下游报错 */
internal fun removeProvidersOfType(providersJson: String, type: String): String {
    return runCatching {
        val root = JsonInstant.parseToJsonElement(providersJson) as? JsonArray
            ?: return@runCatching providersJson
        val kept = root.filterNot { provider ->
            (provider as? JsonObject)?.get("type")?.jsonPrimitiveOrNull?.contentOrNull == type
        }
        if (kept.size == root.size) providersJson else JsonInstant.encodeToString(JsonArray(kept))
    }.getOrDefault(providersJson)
}

internal const val REMOVED_PROVIDER_TYPE = "deepseek_web"
