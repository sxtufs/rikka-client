package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

internal fun deepSeekModelType(modelId: String): String = when (modelId) {
    "deepseek-chat", "deepseek-reasoner" -> "default"
    else -> modelId.ifBlank { "default" }
}

/**
 * 使用 chat.deepseek.com 网页账号（而非 platform API Key）的提供商。
 *
 * 网页接口没有多轮消息数组，也没有工具调用：请求前把整段对话拼成一段 prompt，
 * 由 DeepSeek 网页端自己的对话接口生成回复，所以这里不支持内置工具。
 */
class DeepSeekProvider(
    private val client: DeepSeekWebClient,
    private val repository: DeepSeekAccountRepository,
    private val json: Json,
) : Provider<ProviderSetting.DeepSeekWeb> {
    override suspend fun listModels(providerSetting: ProviderSetting.DeepSeekWeb): List<Model> =
        providerSetting.models.ifEmpty { DEFAULT_MODELS }

    override suspend fun generateText(
        providerSetting: ProviderSetting.DeepSeekWeb,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        var accumulated = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        streamText(providerSetting, messages, params).collect { chunk ->
            accumulated = handler.handle(accumulated, chunk)
        }
        val message = accumulated.last()
        return TextGenerationResult(
            id = message.id.toString(),
            model = params.model.modelId,
            message = message,
            finishReason = "stop",
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.DeepSeekWeb,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val account = repository.acquire()
        val prompt = buildPrompt(messages)
        val thinking = params.reasoningLevel != ReasoningLevel.OFF &&
            (params.model.abilities.contains(ModelAbility.REASONING) || params.model.modelId.contains("reasoner"))
        val events = client.completion(
            token = account.token,
            cookie = account.cookie,
            prompt = prompt,
            modelType = deepSeekModelType(params.model.modelId),
            thinkingEnabled = thinking,
            searchEnabled = false,
        )
        var thinkId: String? = null
        var textId: String? = null
        events.collect { event ->
            when (event) {
                is DeepSeekStreamEvent.Delta -> when (event.part) {
                    DeepSeekTextPart.THINK -> {
                        if (thinkId == null) {
                            thinkId = "deepseek-think-${Uuid.random()}"
                            emit(StreamChunk.ReasoningStart(thinkId!!))
                        }
                        emit(StreamChunk.ReasoningDelta(thinkId!!, event.text))
                    }
                    DeepSeekTextPart.RESPONSE -> {
                        if (textId == null) {
                            textId = "deepseek-text-${Uuid.random()}"
                            emit(StreamChunk.TextStart(textId!!))
                        }
                        emit(StreamChunk.TextDelta(textId!!, event.text))
                    }
                }
                DeepSeekStreamEvent.Done -> Unit
            }
        }
        thinkId?.let { emit(StreamChunk.ReasoningEnd(it)) }
        textId?.let { emit(StreamChunk.TextEnd(it)) }
        emit(StreamChunk.Finish(finishReason = "stop", model = params.model.modelId))
    }

    internal fun buildPrompt(messages: List<UIMessage>): String {
        val system = messages.filter { it.role == MessageRole.SYSTEM }
            .mapNotNull { it.plainText() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val turns = messages.mapNotNull { message ->
            if (message.role == MessageRole.SYSTEM) return@mapNotNull null
            val text = message.plainText()?.ifBlank { null } ?: return@mapNotNull null
            val prefix = when (message.role) {
                MessageRole.USER -> "User"
                MessageRole.ASSISTANT -> "Assistant"
                MessageRole.TOOL -> "Tool"
                MessageRole.SYSTEM -> return@mapNotNull null
            }
            "$prefix: $text"
        }
        return buildList {
            if (system.isNotBlank()) add("System instructions:\n$system")
            addAll(turns)
            if (isEmpty()) add("Continue the conversation.")
        }.joinToString("\n\n")
    }

    private fun UIMessage.plainText(): String? {
        val texts = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        val hasUnsupportedAttachment = parts.any {
            it is UIMessagePart.Image || it is UIMessagePart.Document || it is UIMessagePart.Video ||
                it is UIMessagePart.Audio
        }
        if (!hasUnsupportedAttachment) return texts.joinToString("\n")
        return (texts + "[Attachment omitted: the DeepSeek web provider only supports text]")
            .joinToString("\n")
    }

    companion object {
        private val DEFAULT_MODELS = listOf(
            Model(
                modelId = "deepseek-chat",
                displayName = "DeepSeek Chat",
                abilities = emptyList(),
            ),
            Model(
                modelId = "deepseek-reasoner",
                displayName = "DeepSeek Reasoner",
                abilities = listOf(ModelAbility.REASONING),
            ),
            Model(
                modelId = "deepseek-v4-Pro",
                displayName = "DeepSeek V4 Pro",
                abilities = emptyList(),
            ),
            Model(
                modelId = "deepseek-v4-flash",
                displayName = "DeepSeek V4 Flash",
                abilities = emptyList(),
            ),
            Model(
                modelId = "deepseek-v4.1-flash",
                displayName = "DeepSeek V4.1 Flash",
                abilities = emptyList(),
            ),
        )
    }
}
