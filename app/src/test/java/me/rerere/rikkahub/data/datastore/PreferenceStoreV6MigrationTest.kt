package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.datastore.migration.removeProvidersOfType
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceStoreV6MigrationTest {
    private val providers = """[
        {"type":"openai","name":"DeepSeek","baseUrl":"https://api.deepseek.com/v1"},
        {"type":"deepseek_web","name":"DeepSeek Web","enabled":true},
        {"type":"google","name":"Google"}
    ]"""

    private fun migrate(json: String): List<ProviderSetting> =
        JsonInstant.decodeFromString<List<ProviderSetting>>(removeProvidersOfType(json, "deepseek_web"))

    @Test
    fun `stored deepseek web providers are dropped so the list still decodes`() {
        val decoded = migrate(providers)

        assertEquals(listOf("DeepSeek", "Google"), decoded.map { it.name })
    }

    @Test
    fun `a list without the removed type is left untouched`() {
        val json = """[{"type":"openai","name":"DeepSeek","baseUrl":"https://api.deepseek.com/v1"}]"""

        assertEquals(json, removeProvidersOfType(json, "deepseek_web"))
    }

    @Test
    fun `backup import drops the removed type before decoding`() {
        val migrated = SettingsJsonMigrator.migrate("""{"providers":$providers,"other":1}""")

        val types = JsonInstant.parseToJsonElement(migrated).jsonObject["providers"]!!.jsonArray
            .map { it.jsonObject["type"]!!.jsonPrimitive.content }

        assertEquals(listOf("openai", "google"), types)
    }
}
