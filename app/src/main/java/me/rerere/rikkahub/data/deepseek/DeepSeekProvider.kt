package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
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

internal fun deepSeekModelType(modelId: String): String {
    val id = modelId.removePrefix("deepseek-").removeSuffix("-search")
    return when {
        id.startsWith("chat") || id.startsWith("reasoner") ->
            id.substringAfter("-", "").ifBlank { "default" }
        // 早先那几个 deepseek-v4-* 只是展示名，服务端认的是 default / expert 这类模式
        id.startsWith("v4") -> "default"
        else -> id.ifBlank { "default" }
    }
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
    @Volatile
    private var catalogCache: Pair<Long, List<Model>>? = null

    override suspend fun listModels(providerSetting: ProviderSetting.DeepSeekWeb): List<Model> =
        providerSetting.models.ifEmpty { discoverModels() ?: DEFAULT_MODELS }

    /**
     * 网页端可用模式以服务端 `client/settings?scope=model` 为准：DeepSeek 增删模式时这里会自动跟上。
     * 拉不到（没登录、断网、被 WAF 拦）就回退到内置列表，不影响开始对话。
     */
    private suspend fun discoverModels(): List<Model>? {
        val cached = catalogCache
        if (cached != null && System.currentTimeMillis() - cached.first < CATALOG_TTL_MS) {
            return cached.second
        }
        val account = runCatching { repository.acquire() }.getOrNull() ?: return null
        val configs = withTimeoutOrNull(CATALOG_TIMEOUT_MS) {
            runCatching { client.fetchModelConfigs(account.token, account.cookie) }.getOrDefault(emptyList())
        }?.takeIf { it.isNotEmpty() } ?: return null
        val models = deepSeekModelsFrom(configs)
        if (models.isEmpty()) return null
        catalogCache = System.currentTimeMillis() to models
        return models
    }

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
        val tools = params.tools
        var account = repository.acquire()
        var retriedWithAnotherAccount = false
        var retriedWithFreshSession = false
        while (true) {
            var emitted = false
            try {
                streamOnce(account, messages, params, tools).collect { chunk ->
                    emitted = true
                    emit(chunk)
                }
                // 这一轮能正常跑完，说明账号没问题
                if (account.status == DeepSeekTokenStatus.INVALID) repository.markAvailable(account.id)
                return@flow
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (e is DeepSeekApiException && e.rateLimited) {
                    repository.markRateLimited(account.id)
                    if (!emitted && !retriedWithAnotherAccount) {
                        retriedWithAnotherAccount = true
                        val other = runCatching {
                            repository.acquire(exclude = setOf(account.id))
                        }.getOrNull()
                        if (other != null) {
                            account = other
                            continue
                        }
                    }
                    throw deepSeekRateLimitError(repository.cooldownUntil())
                }
                val authFailure = e is DeepSeekApiException && e.isAuthError()
                // 只有确认原始登录凭证过期才判死账号：网页接口偶发拒绝一次、校验时网络抖一下，
                // 都不该让用户重新登录
                val loginState = if (authFailure) repository.checkLogin(account) else DeepSeekLoginState.UNKNOWN
                val loginExpired = loginState == DeepSeekLoginState.EXPIRED
                if (loginExpired) repository.markInvalid(account.id)
                // 登录还有效（或校验不了）却被告知 token 无效，多半是缓存下来的会话/access token 过期了
                if (authFailure && !loginExpired && !emitted && !retriedWithFreshSession) {
                    retriedWithFreshSession = true
                    client.clearCachedSession(account.token, params.sessionId)
                    continue
                }
                if (loginExpired && !emitted && !retriedWithAnotherAccount) {
                    retriedWithAnotherAccount = true
                    val other = runCatching {
                        repository.acquire(exclude = setOf(account.id))
                    }.getOrNull()
                    if (other != null) {
                        account = other
                        continue
                    }
                }
                throw if (authFailure) deepSeekAuthError() else e
            }
        }
    }

    private fun streamOnce(
        account: DeepSeekAccount,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        tools: List<Tool>,
    ): Flow<StreamChunk> = flow {
        val fullPrompt = DeepSeekPrompt.build(messages, tools, json)
        // 会话还能复用时只发新增的尾部；会话过期后要整段重发，先按上限裁掉中段历史，
        // 否则一次 POST 十几万字符的 prompt 最容易换来空回复和限流
        val prompt = if (client.canReuseSession(params.sessionId, fullPrompt)) {
            fullPrompt
        } else {
            DeepSeekPrompt.build(messages, tools, json, maxTranscriptChars = DeepSeekPrompt.MAX_TRANSCRIPT_CHARS)
        }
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
        private const val CATALOG_TTL_MS = 10 * 60 * 1000L
        private const val CATALOG_TIMEOUT_MS = 8_000L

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
                modelId = "deepseek-chat-expert",
                displayName = "DeepSeek Expert",
                abilities = listOf(ModelAbility.TOOL),
            ),
            Model(
                modelId = "deepseek-reasoner-expert",
                displayName = "DeepSeek Expert Thinking",
                abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL),
            ),
        )
    }
}
