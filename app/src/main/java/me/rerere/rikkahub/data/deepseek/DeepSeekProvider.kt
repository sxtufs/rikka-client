package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

internal fun deepSeekModelType(modelId: String): String = when (modelId) {
    "deepseek-chat", "deepseek-reasoner" -> "default"
    else -> modelId.ifBlank { "default" }
}

/**
 * 使用 chat.deepseek.com 网页账号（而非 platform API Key）的提供商。
 *
 * 网页接口没有多轮消息数组，也没有原生工具调用：请求前把整段对话（含系统提示、工具定义和工具结果）
 * 拼成一段 prompt，回复里的 `<tool_call>` 块由 [DeepSeekToolProtocol] 还原成工具调用分片，
 * 交给 AgentLoop 执行内置 MCP 工具、工作区工具等。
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
        val tools = params.tools
        val prompt = DeepSeekPrompt.build(messages, tools, json)
        val splitter = if (tools.isNotEmpty()) DeepSeekToolCallSplitter(json) else null
        val thinking = params.reasoningLevel != ReasoningLevel.OFF &&
            (params.model.abilities.contains(ModelAbility.REASONING) || params.model.modelId.contains("reasoner"))
        val events = client.completion(
            token = account.token,
            cookie = account.cookie,
            prompt = prompt,
            modelType = deepSeekModelType(params.model.modelId),
            thinkingEnabled = thinking,
            searchEnabled = false,
            sessionKey = params.sessionId,
        )
        var thinkId: String? = null
        var textId: String? = null
        suspend fun emitText(text: String) {
            if (text.isEmpty()) return
            if (textId == null) {
                textId = "deepseek-text-${Uuid.random()}"
                emit(StreamChunk.TextStart(textId!!))
            }
            emit(StreamChunk.TextDelta(textId!!, text))
        }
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
                    DeepSeekTextPart.RESPONSE -> emitText(splitter?.push(event.text) ?: event.text)
                }
                DeepSeekStreamEvent.Done -> Unit
            }
        }
        val toolCalls = splitter?.let { s ->
            emitText(s.finish())
            s.toolCalls
        }.orEmpty()
        thinkId?.let { emit(StreamChunk.ReasoningEnd(it)) }
        textId?.let { emit(StreamChunk.TextEnd(it)) }
        toolCalls.forEach { call ->
            val id = "deepseek-tool-${Uuid.random()}"
            emit(StreamChunk.ToolCallStart(id = id, toolName = call.name))
            emit(StreamChunk.ToolCallDelta(id = id, inputDelta = call.arguments))
            emit(StreamChunk.ToolCallEnd(id))
        }
        emit(
            StreamChunk.Finish(
                finishReason = if (toolCalls.isEmpty()) "stop" else "tool_calls",
                model = params.model.modelId,
            )
        )
    }

    internal fun buildPrompt(messages: List<UIMessage>, tools: List<Tool> = emptyList()): String =
        DeepSeekPrompt.build(messages, tools, json)

    companion object {
        private val DEFAULT_MODELS = listOf(
            Model(
                modelId = "deepseek-chat",
                displayName = "DeepSeek Chat",
                abilities = listOf(ModelAbility.TOOL),
            ),
            Model(
                modelId = "deepseek-reasoner",
                displayName = "DeepSeek Reasoner",
                abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL),
            ),
            Model(
                modelId = "deepseek-v4-Pro",
                displayName = "DeepSeek V4 Pro",
                abilities = listOf(ModelAbility.TOOL),
            ),
            Model(
                modelId = "deepseek-v4-flash",
                displayName = "DeepSeek V4 Flash",
                abilities = listOf(ModelAbility.TOOL),
            ),
            Model(
                modelId = "deepseek-v4.1-flash",
                displayName = "DeepSeek V4.1 Flash",
                abilities = listOf(ModelAbility.TOOL),
            ),
        )
    }
}
