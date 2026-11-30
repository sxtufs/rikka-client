package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.Dispatchers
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

class DeepSeekApiException(
    val httpStatus: Int,
    val code: Int = 0,
    message: String,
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
    suspend fun fetchProfile(token: String, cookie: String): DeepSeekProfile = withContext(Dispatchers.IO) {
        val bizData = request(token, cookie, "GET", "/api/v0/users/current")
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

    suspend fun createSession(token: String, cookie: String): String = withContext(Dispatchers.IO) {
        val bizData = request(token, cookie, "POST", "/api/v0/chat_session/create", buildJsonObject {})
        bizData?.get("chat_session")?.stringField("id")
            ?: throw DeepSeekApiException(200, message = "DeepSeek did not return a chat session id")
    }

    suspend fun deleteSession(token: String, cookie: String, sessionId: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                request(token, cookie, "POST", "/api/v0/chat_session/delete", buildJsonObject {
                    put("chat_session_id", sessionId)
                })
            }
        }
    }

    /**
     * 发送一轮提问并返回增量。网页接口没有多轮消息数组，历史由调用方拼进 [prompt]；
     * 每次请求使用一个临时会话并在结束时删除，避免在账号的网页会话列表里留下痕迹。
     */
    fun completion(
        token: String,
        cookie: String,
        prompt: String,
        modelType: String,
        thinkingEnabled: Boolean,
        searchEnabled: Boolean,
    ): Flow<DeepSeekStreamEvent> = flow {
        val sessionId = createSession(token, cookie)
        try {
            val challenge = createPowChallenge(token, cookie)
            val answer = DeepSeekPow.solve(challenge)
            val body = buildJsonObject {
                put("chat_session_id", sessionId)
                put("parent_message_id", JsonNull)
                put("model_type", modelType)
                put("prompt", prompt)
                put("ref_file_ids", JsonArray(emptyList()))
                put("thinking_enabled", thinkingEnabled)
                put("search_enabled", searchEnabled)
                put("action", JsonNull)
                put("preempt", false)
            }
            val request = requestBuilder(token, cookie, "POST", COMPLETION_PATH, body)
                .header("x-ds-pow-response", powResponseHeader(challenge, answer))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw response.toApiException()
                }
                val source = response.body.source()
                val parser = DeepSeekPatchParser()
                var event = ""
                val dataLines = mutableListOf<String>()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (dataLines.isNotEmpty()) {
                            val payload = dataLines.joinToString("\n")
                            dataLines.clear()
                            val finished = handleFrame(event, payload, parser) { emit(it) }
                            if (finished) return@use
                        }
                        event = ""
                        continue
                    }
                    when {
                        line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> dataLines += line.removePrefix("data:").trim()
                    }
                }
                emit(DeepSeekStreamEvent.Done)
            }
        } finally {
            deleteSession(token, cookie, sessionId)
        }
    }.flowOn(Dispatchers.IO)

    /** 返回 true 表示服务端已经结束本轮 */
    private suspend fun handleFrame(
        event: String,
        payload: String,
        parser: DeepSeekPatchParser,
        emit: suspend (DeepSeekStreamEvent) -> Unit,
    ): Boolean {
        if (event == "close") return true
        val data = runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: return false
        parser.apply(data).forEach { emit(it) }
        return false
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
        return DeepSeekApiException(httpStatus = this.code, code = businessCode, message = message)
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
