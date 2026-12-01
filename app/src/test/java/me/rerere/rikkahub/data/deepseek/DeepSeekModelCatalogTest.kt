package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.ModelAbility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekModelCatalogTest {
    // 与网页端 client/settings?scope=model 同形，只保留用到的字段
    private val settingsJson = Json.parseToJsonElement(
        """
        {
          "settings": {
            "model_configs": {
              "value": [
                {"model_type": "default", "name": "Fast", "enabled": true, "switchable": true,
                 "file_feature": {"token_limit": 1000000, "token_limit_with_thinking": 128000}},
                {"model_type": "expert", "name": "Expert", "enabled": true, "switchable": true},
                {"model_type": "internal", "name": "Internal", "enabled": false, "switchable": true}
              ]
            }
          }
        }
        """.trimIndent()
    )

    @Test
    fun `parses enabled model modes and keeps the thinking token limit`() {
        val configs = parseModelConfigs(settingsJson as JsonObject)

        assertEquals(listOf("default", "expert", "internal"), configs.map { it.modelType })
        assertEquals(128000, configs.first().contextWindow)
        assertEquals(false, configs.last().enabled)
    }

    @Test
    fun `builds plain and thinking models for every usable mode`() {
        val models = deepSeekModelsFrom(parseModelConfigs(settingsJson as JsonObject))

        assertEquals(
            listOf(
                "deepseek-chat",
                "deepseek-reasoner",
                "deepseek-chat-expert",
                "deepseek-reasoner-expert",
            ),
            models.map { it.modelId },
        )
        assertEquals("Fast", models.first().displayName)
        assertTrue(models[1].abilities.contains(ModelAbility.REASONING))
        assertTrue(!models[0].abilities.contains(ModelAbility.REASONING))
        assertEquals(128000, models[1].contextLength)
    }

    @Test
    fun `missing or unknown payload falls back to an empty list`() {
        assertTrue(parseModelConfigs(null).isEmpty())
        assertTrue(parseModelConfigs(Json.parseToJsonElement("{}") as JsonObject).isEmpty())
        assertTrue(parseModelConfigs(Json.parseToJsonElement("""{"settings":{}}""") as JsonObject).isEmpty())
    }

    @Test
    fun `model ids resolve to the model_type the web api expects`() {
        assertEquals("default", deepSeekModelType("deepseek-chat"))
        assertEquals("default", deepSeekModelType("deepseek-reasoner"))
        assertEquals("expert", deepSeekModelType("deepseek-chat-expert"))
        assertEquals("expert", deepSeekModelType("deepseek-reasoner-expert"))
        assertEquals("expert", deepSeekModelType("deepseek-reasoner-expert-search"))
        assertEquals("vision", deepSeekModelType("deepseek-vision"))
        assertEquals("default", deepSeekModelType("deepseek-v4-Pro"))
    }
}
