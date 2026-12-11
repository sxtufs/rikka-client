package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import java.util.concurrent.ConcurrentHashMap

private const val MAX_EMPTY_ATTEMPTS = 3
private const val MAX_BODY_SNIPPET = 2000
// 网页端现在发的客户端版本号；不带这些头的裸请求会被判成 INVALID_TOKEN
private const val CLIENT_VERSION = "2.0.0"
private val RESPONSE_MESSAGE_ID = Regex("\"response_message_id\"\\s*:\\s*\"?(\\d+)\"?")
private const val USER_PATH = "/api/v0/users/current"
private const val MODEL_SETTINGS_PATH = "/api/v0/client/settings?scope=model"

/** `/api/v0/users/current` 换来的 access token 有效期一小时，提前一点刷新 */
private const val ACCESS_TOKEN_TTL_MS = 50 * 60 * 1000L

class DeepSeekApiException(
    val httpStatus: Int,
    val code: Int = 0,
    message: String,
    /** 服务端明确表示“太快了”：这一轮不是账号或会话的问题，重发只会更糟，要换账号或等一会儿 */
    val rateLimited: Boolean = false,
) : Exception(message)

sealed interface DeepSeekStreamEvent {
    data class Delta(val part: DeepSeekTextPart, val text: String) : DeepSeekStreamEvent
    data object Done : DeepSeekStreamEvent
}

enum class DeepSeekTextPart { THINK, RESPONSE }

/**
 * chat.deepseek.com 网页端使用的私有接口客户端。
 *
 * 认证只依赖网页登录后的 `userToken`（cookie 一并带上做 Web 端指纹校验）。对话接口前要先取
 * 一份工作量证明挑战并在本地求解，结果放在 `x-ds-pow-response` 头里；回复是 JSON Patch 风格的 SSE 流。
 */
class DeepSeekWebClient(
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val sessions = DeepSeekSessionCache()
    private val accessTokens = ConcurrentHashMap<String, CachedAccessToken>()
    // 每个 userToken 记住哪种凭证真的过了鉴权，下次直接用，避免每轮都白试一遍
    private val authModes = ConcurrentHashMap<String, DeepSeekAuthMode>()

    private data class CachedAccessToken(val token: String, val expiresAt: Long)

    private fun authMode(userToken: String): DeepSeekAuthMode =
        authModes[userToken] ?: DeepSeekAuthMode.EXCHANGED

    private fun rememberAuthMode(userToken: String, mode: DeepSeekAuthMode) {
        authModes[userToken] = mode
    }

    private fun authFor(userToken: String, cookie: String, step: DeepSeekAuthPlan.Step): String = when (step.mode) {
        DeepSeekAuthMode.RAW -> userToken
        DeepSeekAuthMode.EXCHANGED -> accessToken(userToken, cookie, forceRefresh = step.forceRefresh)
    }

    /**
     * 网页登录拿到的 `userToken` 是长期有效的刷新凭证，对话接口却要求用它向 `/api/v0/users/current`
     * 换来的 access token（有效期约一小时）。直接拿 `userToken` 打对话接口能撑一阵，之后就一直
     * 返回 INVALID_TOKEN；这里缓存换来的 access token，过期或鉴权失败时再换一次。
     */
    private fun accessToken(userToken: String, cookie: String, forceRefresh: Boolean = false): String {
        val cached = accessTokens[userToken]
        if (!forceRefresh && cached != null && System.currentTimeMillis() < cached.expiresAt) {
            return cached.token
        }
        val fresh = request(userToken, cookie, "GET", USER_PATH)?.stringField("token")
            ?.takeIf { it.isNotBlank() }
        if (fresh != null) {
            accessTokens[userToken] = CachedAccessToken(fresh, System.currentTimeMillis() + ACCESS_TOKEN_TTL_MS)
            return fresh
        }
        accessTokens.remove(userToken)
        return cached?.token ?: userToken
    }

    /** 丢掉某个账号的会话和 access token，下一次请求从全新的会话开始 */
    internal fun clearCachedSession(userToken: String, sessionKey: String?) {
        accessTokens.remove(userToken)
        sessionKey?.let { sessions.remove(it) }
    }

    /**
     * 这一轮的 prompt 是否还能只发新增的尾部。发不了尾部就要把整段对话重发一次，
     * 调用方据此决定要不要先按 [DeepSeekPrompt.MAX_TRANSCRIPT_CHARS] 裁掉中段历史。
     */
    internal fun canReuseSession(sessionKey: String?, prompt: String): Boolean =
        sessionKey != null && canReuseSession(sessions.get(sessionKey), prompt)

    private fun parentIdValue(id: String?): JsonElement {
        if (id == null) return JsonNull
        return id.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(id)
    }
    suspend fun fetchProfile(token: String, cookie: String): DeepSeekProfile = withContext(Dispatchers.IO) {
        val bizData = request(token, cookie, "GET", USER_PATH)
        bizData?.stringField("token")?.takeIf { it.isNotBlank() }?.let {
            accessTokens[token] = CachedAccessToken(it, System.currentTimeMillis() + ACCESS_TOKEN_TTL_MS)
        }
        val user = bizData?.get("user")?.takeIf { it is JsonObject } ?: bizData
        DeepSeekProfile(
            userId = user?.stringField("id").orEmpty(),
            name = user?.stringField("name").orEmpty(),
            email = user?.stringField("email")
                ?: user?.stringField("mobile_number")
                ?: user?.stringField("phone_number")
                ?: "",
        )
    }

    /** 网页端当前可用的模型模式，失败时返回空列表交给调用方回退 */
    internal suspend fun fetchModelConfigs(userToken: String, cookie: String): List<DeepSeekModelConfig> =
        withContext(Dispatchers.IO) {
            val plan = DeepSeekAuthPlan(authMode(userToken))
            var attempts = 0
            while (true) {
                val step = plan.step(attempts)
                val auth = try {
                    authFor(userToken, cookie, step)
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    return@withContext emptyList()
                }
                val bizData = try {
                    request(auth, cookie, "GET", MODEL_SETTINGS_PATH)
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    if (e.isDeepSeekAuthFailure() && attempts < plan.size - 1) {
                        accessTokens.remove(userToken)
                        attempts++
                        continue
                    }
                    return@withContext emptyList()
                }
                rememberAuthMode(userToken, step.mode)
                return@withContext parseModelConfigs(bizData)
            }
            @Suppress("UNREACHABLE_CODE")
            emptyList()
        }

    suspend fun createSession(auth: String, cookie: String): String = withContext(Dispatchers.IO) {
        val bizData = request(auth, cookie, "POST", "/api/v0/chat_session/create", buildJsonObject {})
        bizData?.get("chat_session")?.stringField("id")
            ?: throw DeepSeekApiException(200, message = "DeepSeek did not return a chat session id")
    }

    suspend fun deleteSession(auth: String, cookie: String, sessionId: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                request(auth, cookie, "POST", "/api/v0/chat_session/delete", buildJsonObject {
                    put("chat_session_id", sessionId)
                })
            }
        }
    }

    /**
     * 发送一轮提问并返回增量。网页接口没有多轮消息数组，历史由调用方拼进 [prompt]。
     *
     * 传入 [sessionKey]（对话 id）时会复用同一个网页会话：只发送比上一轮多出来的尾部，并把上一轮的
     * 回复 id 作为 parent_message_id，这样模型在服务端就能看到完整历史。每次重发整段历史会让网页接口
     * 判定为脚本并限流（表现为空回复），而中途新建会话又会丢掉上下文。没有可复用的会话时退回临时会话，
     * 发完即删。
     */
    fun completion(
        token: String,
        cookie: String,
        prompt: String,
        modelType: String,
        thinkingEnabled: Boolean,
        searchEnabled: Boolean,
        sessionKey: String? = null,
    ): Flow<DeepSeekStreamEvent> = flow {
        var attempt = 0
        var staleSessionRetried = false
        var authAttempts = 0
        val authPlan = DeepSeekAuthPlan(authMode(token))
        while (true) {
            var deltas = 0
            var nonSseBody = ""
            var responseMessageId: String? = null
            val cached = sessionKey?.let { sessions.get(it) }
            val reuse = canReuseSession(cached, prompt)
            val sentPrompt = if (reuse) prompt.substring(cached!!.sentPrompt.length).trimStart() else prompt
            val step = authPlan.step(authAttempts)
            val auth = authFor(token, cookie, step)
            var keepSession = false
            var createdSessionId: String? = null
            try {
                val sessionId = if (reuse) cached!!.sessionId else createSession(auth, cookie).also {
                    createdSessionId = it
                }
                val challenge = createPowChallenge(auth, cookie)
                val answer = DeepSeekPow.solve(challenge)
                // 浏览器在拿到 pow 结果后会停几十到几百毫秒再发请求，紧密连发容易被当成脚本
                delay(Random.nextLong(80, 320))
                val body = buildJsonObject {
                    put("chat_session_id", sessionId)
                    put("parent_message_id", parentIdValue(if (reuse) cached!!.parentMessageId else null))
                    put("model_type", modelType)
                    put("prompt", sentPrompt)
                    put("ref_file_ids", JsonArray(emptyList()))
                    put("thinking_enabled", thinkingEnabled)
                    put("search_enabled", searchEnabled)
                    put("action", JsonNull)
                    put("preempt", false)
                }
                val request = requestBuilder(auth, cookie, "POST", COMPLETION_PATH, body)
                    .header("x-ds-pow-response", powResponseHeader(challenge, answer))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw response.toApiException()
                    }
                    val source = response.body.source()
                    val parser = DeepSeekPatchParser()
                    var event = ""
                    var sawSse = false
                    val dataLines = mutableListOf<String>()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isEmpty()) {
                            if (dataLines.isNotEmpty()) {
                                val payload = dataLines.joinToString("\n")
                                dataLines.clear()
                                val finished = handleFrame(event, payload, parser) { chunk ->
                                    if (chunk is DeepSeekStreamEvent.Delta) deltas++
                                    emit(chunk)
                                }
                                if (finished) return@use
                            }
                            event = ""
                            continue
                        }
                        when {
                            line.startsWith("event:") -> {
                                event = line.removePrefix("event:").trim()
                                sawSse = true
                            }
                            line.startsWith("data:") -> {
                                val data = line.removePrefix("data:").trim()
                                if (responseMessageId == null) {
                                    responseMessageId = RESPONSE_MESSAGE_ID.find(data)?.groupValues?.get(1)
                                }
                                dataLines += data
                                sawSse = true
                            }
                            nonSseBody.length < MAX_BODY_SNIPPET -> nonSseBody += line + "\n"
                        }
                    }
                    // 200 但不是 SSE：账号被静音、参数错误等情况会把错误放在普通 JSON 里返回
                    if (!sawSse && nonSseBody.isNotBlank()) throw nonSseFailure(nonSseBody)
                }
                // 成功的一轮才把会话留在缓存里，下一轮只发新增的尾部
                if (deltas > 0 && sessionKey != null && responseMessageId != null) {
                    sessions.put(
                        sessionKey,
                        DeepSeekCachedSession(
                            sessionId = sessionId,
                            parentMessageId = responseMessageId,
                            sentPrompt = prompt,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                    keepSession = true
                }
                rememberAuthMode(token, step.mode)
            } catch (e: Throwable) {
                sessionKey?.let { sessions.remove(it) }
                // 鉴权失败：先强制换一次 access token，再退回原始 userToken，几步都过不了才算账号失效
                if (e.isDeepSeekAuthFailure() && authAttempts < authPlan.size - 1) {
                    authAttempts++
                    accessTokens.remove(token)
                    continue
                }
                // 复用的会话可能已在服务端失效：丢掉缓存后用新会话把完整 prompt 再发一次
                val retryable = reuse && !staleSessionRetried && e !is CancellationException &&
                    (e !is DeepSeekApiException || e.httpStatus != 401 && e.httpStatus != 403 && !e.rateLimited)
                if (retryable) {
                    staleSessionRetried = true
                    continue
                }
                if (e.isDeepSeekAuthFailure()) {
                    throw DeepSeekApiException(401, 40003, "The DeepSeek login expired. Sign in again.")
                }
                throw e
            } finally {
                val created = createdSessionId
                if (!keepSession && created != null) runCatching { deleteSession(auth, cookie, created) }
            }
            if (deltas > 0) break
            sessionKey?.let { sessions.remove(it) }
            // 服务端偶尔返回 200 且一个事件都不发（close 里 auto_resume），换新会话重试
            attempt++
            if (attempt >= MAX_EMPTY_ATTEMPTS) {
                throw DeepSeekApiException(
                    httpStatus = 200,
                    message = "DeepSeek returned an empty reply three times. The account is probably rate limited; " +
                        "wait a minute and try again.",
                    rateLimited = true,
                )
            }
            delay(600L * attempt)
        }
        emit(DeepSeekStreamEvent.Done)
    }.flowOn(Dispatchers.IO)

    /** 返回 true 表示服务端已经结束本轮 */
    private suspend fun handleFrame(
        event: String,
        payload: String,
        parser: DeepSeekPatchParser,
        emit: suspend (DeepSeekStreamEvent) -> Unit,
    ): Boolean {
        val data = runCatching { json.parseToJsonElement(payload) }.getOrNull()
        if (data != null) {
            val failure = deepSeekStreamFailure(event, data)
            if (failure != null) {
                throw DeepSeekApiException(200, message = failure.message, rateLimited = failure.rateLimited)
            }
        } else if (event == "error") {
            throw DeepSeekApiException(200, message = payload.ifBlank { "DeepSeek returned an error." })
        }
        if (event == "close") return true
        if (data != null) parser.apply(data).forEach { emit(it) }
        return false
    }

    private fun nonSseFailure(raw: String): DeepSeekApiException {
        val failure = deepSeekNonSseMessage(raw, json) ?: return DeepSeekApiException(
            httpStatus = 200,
            message = "Unexpected DeepSeek response: ${raw.trim().take(200)}",
        )
        return DeepSeekApiException(200, failure.code, failure.message, rateLimited = failure.rateLimited)
    }

    private fun createPowChallenge(token: String, cookie: String): DeepSeekPowChallenge {
        val bizData = request(
            token,
            cookie,
            "POST",
            "/api/v0/chat/create_pow_challenge",
            buildJsonObject { put("target_path", COMPLETION_PATH) },
        )
        val challenge = bizData?.get("challenge")?.takeIf { it is JsonObject }?.jsonObject
            ?: throw DeepSeekApiException(200, message = "DeepSeek did not return a pow challenge")
        return json.decodeFromJsonElement(DeepSeekPowChallenge.serializer(), challenge)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun powResponseHeader(challenge: DeepSeekPowChallenge, answer: Long): String {
        val payload = buildJsonObject {
            put("algorithm", challenge.algorithm)
            put("challenge", challenge.challenge)
            put("salt", challenge.salt)
            put("answer", answer)
            put("signature", challenge.signature)
            put("target_path", challenge.targetPath.ifBlank { COMPLETION_PATH })
        }
        return Base64.encode(payload.toString().encodeToByteArray())
    }

    /** 返回 biz_data；接口的业务错误和 HTTP 错误都转成 [DeepSeekApiException] */
    private fun request(
        token: String,
        cookie: String,
        method: String,
        path: String,
        body: JsonObject? = null,
    ): JsonObject? {
        val request = requestBuilder(token, cookie, method, path, body).build()
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                throw response.toApiException(text)
            }
            val envelope = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw DeepSeekApiException(response.code, message = "Unexpected DeepSeek response")
            val code = (envelope["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            if (code != 0) {
                val msg = (envelope["msg"] as? JsonPrimitive)?.contentOrNull ?: "DeepSeek request failed"
                throw DeepSeekApiException(response.code, code, msg)
            }
            val data = envelope["data"]?.takeIf { it is JsonObject }?.jsonObject ?: return null
            val bizCode = (data["biz_code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            if (bizCode != 0) {
                val msg = (data["biz_msg"] as? JsonPrimitive)?.contentOrNull ?: "DeepSeek request failed"
                throw DeepSeekApiException(response.code, bizCode, msg)
            }
            return data["biz_data"]?.takeIf { it is JsonObject }?.jsonObject
        }
    }

    /**
     * 网页端有两套请求头：对话/挑战/用户信息接口不带 `x-client-*` 块，只有客户端设置类接口才带。
     * 按抓包的顺序发送，尽量贴近浏览器本身发出的请求。
     */
    private fun requestBuilder(
        token: String,
        cookie: String,
        method: String,
        path: String,
        body: JsonObject?,
    ): Request.Builder {
        val builder = Request.Builder()
            .url(BASE_URL + path)
            .header("authorization", "Bearer $token")
            .header("accept-language", "en-US,en;q=0.9")
            .header("user-agent", USER_AGENT)
            .header("content-type", "application/json")
            .header("accept", "*/*")
            .header("origin", BASE_URL)
            .header("sec-fetch-site", "same-origin")
            .header("sec-fetch-mode", "cors")
            .header("sec-fetch-dest", "empty")
            .header("referer", "$BASE_URL/")
            .header("x-client-platform", "web")
            .header("x-client-version", CLIENT_VERSION)
            .header("x-app-version", CLIENT_VERSION)
            .header("accept-encoding", "gzip, deflate, br")
            .header("priority", "u=1, i")
        if (cookie.isNotBlank()) {
            builder.header("cookie", cookie)
        }
        return if (method == "GET") {
            builder.get()
        } else {
            builder.method(method, (body ?: buildJsonObject {}).toString().toRequestBody(JSON_MEDIA_TYPE))
        }
    }

    private fun okhttp3.Response.toApiException(body: String? = null): DeepSeekApiException {
        val text = body ?: runCatching { this.body.string() }.getOrDefault("")
        val envelope = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
        val businessCode = (envelope?.get("code") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        val message = (envelope?.get("msg") as? JsonPrimitive)?.contentOrNull
            ?: text.take(300).ifBlank { "DeepSeek request failed with HTTP ${this.code}" }
        return DeepSeekApiException(
            httpStatus = this.code,
            code = businessCode,
            message = message,
            rateLimited = this.code == 429 || isDeepSeekRateLimitText(message),
        )
    }

    private fun JsonElement.stringField(name: String): String? {
        val value = (this as? JsonObject)?.get(name) ?: return null
        return (value as? JsonPrimitive)?.contentOrNull
    }

    private companion object {
        const val BASE_URL = "https://chat.deepseek.com"
        const val COMPLETION_PATH = "/api/v0/chat/completion"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

/**
 * chat.deepseek.com 的对话流使用 JSON Patch 风格的分帧：
 * `{"p":"response/fragments/0/content","v":"文本"}` 追加到片段，`{"p":"response/fragments","o":"APPEND",...}`
 * 新增片段。片段有两种类型：THINK（思考）与 RESPONSE（正文）。
 */
internal class DeepSeekPatchParser {
    private data class Fragment(val id: Long, val type: String, var sent: Int)

    private val fragments = mutableListOf<Fragment>()
    private var lastPath = ""

    fun apply(data: JsonElement): List<DeepSeekStreamEvent> {
        val obj = data as? JsonObject ?: return emptyList()
        val deltas = mutableListOf<DeepSeekStreamEvent>()
        val path = obj["p"]?.jsonPrimitive?.contentOrNull
        val op = obj["o"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val value = obj["v"] ?: return emptyList()

        if (path == null) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (text != null) {
                appendText(lastPath, text, deltas)
            } else {
                fragmentSnapshot(value, deltas)
            }
            return deltas
        }

        lastPath = path
        when {
            path == "response/fragments" -> {
                val array = value as? JsonArray ?: return deltas
                if (op == "APPEND") {
                    array.forEach { pushFragment(it, deltas) }
                } else {
                    fragmentSnapshot(array, deltas)
                }
            }
            path.endsWith("/content") -> {
                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return deltas
                appendText(path, text, deltas)
            }
        }
        return deltas
    }

    private fun fragmentSnapshot(value: JsonElement, deltas: MutableList<DeepSeekStreamEvent>) {
        val array = ((value as? JsonObject)?.get("response")?.jsonObject?.get("fragments") as? JsonArray)
            ?: (value as? JsonArray)
            ?: return
        if (array.isEmpty()) return
        val next = array.mapNotNull { parseFragment(it) }
        if (next.size != fragments.size) {
            // 片段数量变化：按快照重建，只转发尚未发送的内容
            val rebuilt = next.mapIndexed { index, fragment ->
                val previous = fragments.getOrNull(index)
                val already = previous?.takeIf { it.id == fragment.id && it.type == fragment.type }?.sent ?: 0
                emitFragment(fragment.type, fragment.content.drop(already.coerceIn(0, fragment.content.length)), deltas)
                Fragment(fragment.id, fragment.type, fragment.content.length)
            }
            fragments.clear()
            fragments.addAll(rebuilt)
        } else {
            next.forEachIndexed { index, fragment ->
                val previous = fragments[index]
                val already = if (previous.id == fragment.id && previous.type == fragment.type) {
                    previous.sent.coerceIn(0, fragment.content.length)
                } else {
                    0
                }
                emitFragment(fragment.type, fragment.content.drop(already), deltas)
                fragments[index] = Fragment(fragment.id, fragment.type, fragment.content.length)
            }
        }
        lastPath = "response/fragments/-1/content"
    }

    private fun pushFragment(element: JsonElement, deltas: MutableList<DeepSeekStreamEvent>) {
        val fragment = parseFragment(element) ?: return
        fragments += Fragment(fragment.id, fragment.type, fragment.content.length)
        emitFragment(fragment.type, fragment.content, deltas)
        lastPath = "response/fragments/-1/content"
    }

    private fun appendText(path: String, text: String, deltas: MutableList<DeepSeekStreamEvent>) {
        if (text.isEmpty() || !path.endsWith("/content")) return
        val fragment = fragments.getOrNull(fragmentIndex(path)) ?: return
        fragment.sent += text.length
        emitFragment(fragment.type, text, deltas)
    }

    private fun fragmentIndex(path: String): Int {
        val segment = path.split('/').getOrNull(2) ?: return -1
        val index = segment.toIntOrNull() ?: return -1
        return if (index < 0) fragments.lastIndex else index
    }

    private fun emitFragment(
        type: String,
        text: String,
        deltas: MutableList<DeepSeekStreamEvent>,
    ) {
        if (text.isEmpty()) return
        val part = when (type) {
            "THINK" -> DeepSeekTextPart.THINK
            "RESPONSE" -> DeepSeekTextPart.RESPONSE
            else -> return
        }
        deltas += DeepSeekStreamEvent.Delta(part, text)
    }

    private fun parseFragment(element: JsonElement): FragmentInfo? {
        val obj = element as? JsonObject ?: return null
        return FragmentInfo(
            id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: 0,
            type = (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            content = (obj["content"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }

    private data class FragmentInfo(val id: Long, val type: String, val content: String)
}
