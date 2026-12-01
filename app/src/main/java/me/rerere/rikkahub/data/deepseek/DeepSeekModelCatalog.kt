package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility

/** `GET /api/v0/client/settings?scope=model` 里的一条模式配置 */
internal data class DeepSeekModelConfig(
    val modelType: String,
    val displayName: String,
    val enabled: Boolean,
    val switchable: Boolean,
    val contextWindow: Int?,
)

/**
 * 解析 model_configs：`data.biz_data.settings.model_configs.value`。
 * 网页端每个模型模式（快速 / 专家 …）是一条配置，思考与否由请求里的 thinking_enabled 决定。
 */
internal fun parseModelConfigs(bizData: JsonObject?): List<DeepSeekModelConfig> {
    val value = bizData
        ?.get("settings")?.jsonObject
        ?.get("model_configs")?.jsonObject
        ?.get("value") as? JsonArray ?: return emptyList()
    return value.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val type = obj.stringOrNull("model_type")
        if (type.isEmpty()) return@mapNotNull null
        val fileFeature = obj["file_feature"] as? JsonObject
        val window = fileFeature?.intOrNull("token_limit_with_thinking")
            ?: fileFeature?.intOrNull("token_limit")
        DeepSeekModelConfig(
            modelType = type,
            displayName = obj.stringOrNull("name"),
            enabled = obj.booleanOrNull("enabled") ?: true,
            switchable = obj.booleanOrNull("switchable") ?: true,
            contextWindow = window,
        )
    }
}

/** 把模式配置转成模型列表：每个可用模式给「普通」和「思考」两个模型 */
internal fun deepSeekModelsFrom(configs: List<DeepSeekModelConfig>): List<Model> = configs
    .filter { it.enabled && it.switchable }
    .flatMap { config ->
        val (plainId, thinkingId) = deepSeekModelIds(config.modelType)
        val label = config.displayName.ifBlank { config.modelType }
        listOf(
            Model(
                modelId = plainId,
                displayName = label,
                abilities = listOf(ModelAbility.TOOL),
                contextLength = config.contextWindow ?: 1_000_000,
            ),
            Model(
                modelId = thinkingId,
                displayName = "$label (Thinking)",
                abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL),
                contextLength = config.contextWindow ?: 1_000_000,
            ),
        )
    }
    .distinctBy { it.modelId }

private fun deepSeekModelIds(modelType: String): Pair<String, String> = when (modelType) {
    "default" -> "deepseek-chat" to "deepseek-reasoner"
    else -> "deepseek-chat-$modelType" to "deepseek-reasoner-$modelType"
}

private fun JsonObject.stringOrNull(key: String): String =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

private fun JsonObject.booleanOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.intOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
