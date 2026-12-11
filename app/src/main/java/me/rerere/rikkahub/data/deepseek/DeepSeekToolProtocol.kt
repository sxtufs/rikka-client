package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool

internal data class DeepSeekToolCall(
    val name: String,
    val arguments: String,
)

/** 一层调用封装：开头和结尾标记，中间要么是 JSON，要么是若干 invoke 块 */
internal data class DeepSeekToolWrapper(val open: String, val close: String)

/**
 * chat.deepseek.com 的网页接口没有原生工具调用，只有一段 prompt 进、一段文本出。
 * 这里定义一套固定标记的文本协议：工具定义写进系统提示词，模型在正文里用 `<tool_call>` 块声明调用，
 * [DeepSeekProvider] 再把正文里的块解析成 [me.rerere.ai.ui.StreamChunk.ToolCallStart] 等分片交给 AgentLoop 执行。
 */
internal object DeepSeekToolProtocol {
    const val OPEN = "<tool_call>"
    const val CLOSE = "</tool_call>"

    private const val DSML_BAR = "\uFF5C"

    /**
     * 提示词只要 `<tool_call>`，但 DeepSeek 自家的模型换写法时不会报错，只会把整块调用当成正文：
     * 对话看起来像“没理工具”，实际是解析器不认。这里把线上见过的几种封装都收下来 ——
     * DSML 的 `tool_calls` / `function_calls`（全角 `｜` 和 ASCII `|` 两种写法）、
     * Anthropic 风格的 `function_calls` + `invoke`，以及只包一层的 `function_call`。
     */
    val WRAPPERS: List<DeepSeekToolWrapper> = buildList {
        add(DeepSeekToolWrapper(OPEN, CLOSE))
        add(DeepSeekToolWrapper("<function_call>", "</function_call>"))
        add(DeepSeekToolWrapper("<function_calls>", "</function_calls>"))
        listOf("tool_calls", "function_calls", "toolcalls", "tool").forEach { tag ->
            add(DeepSeekToolWrapper("<${DSML_BAR}DSML${DSML_BAR}$tag>", "</${DSML_BAR}DSML${DSML_BAR}$tag>"))
            add(DeepSeekToolWrapper("<|DSML|$tag>", "</|DSML|$tag>"))
        }
    }.sortedByDescending { it.open.length }

    fun instructions(tools: List<Tool>, json: Json): String = buildString {
        appendLine("Tool calling:")
        appendLine(
            "You can use the tools listed below to read or change things on the user's device and workspace. " +
                "To call a tool, write one block per call, exactly in this form:"
        )
        appendLine(OPEN)
        appendLine("""{"name": "tool_name", "arguments": {"argument": "value"}}""")
        appendLine(CLOSE)
        appendLine("Rules:")
        appendLine("- \"arguments\" is a JSON object matching the tool's parameters; use {} when it takes none.")
        appendLine("- Several calls may appear in one reply, one block each.")
        appendLine("- Write the block as plain text, never inside a code fence, never escaped.")
        appendLine(
            "- Do not describe the call in prose and do not invent its result; wait for the tool result message."
        )
        appendLine("- After a \"Tool result (...)\" message, use it and either answer the user or call more tools.")
        appendLine("- Only call a tool when it is useful; answer directly when no tool is needed.")
        appendLine("Available tools:")
        if (DeepSeekToolDisclosure.appliesTo(tools)) {
            appendLine(DeepSeekToolDisclosure.indexLines(tools))
            appendLine(
                "The parameter schemas above are omitted to save context. Call " +
                    "${DeepSeekToolDisclosure.TOOL_NAME} with the tool names you need to get their schemas, " +
                    "then call them."
            )
            tools.filter { it.name == DeepSeekToolDisclosure.TOOL_NAME }
                .forEach { appendLine(DeepSeekToolDisclosure.definition(it, json)) }
        } else {
            tools.sortedBy { it.name }
                .forEach { appendLine(DeepSeekToolDisclosure.definition(it, json)) }
        }
    }

    /** 解析一个 `<tool_call>` 块的内容；不是合法调用时返回 null，调用方按正文原样回退。 */
    fun parseBlock(block: String, json: Json): DeepSeekToolCall? {
        val text = block.trim().removeFence().trim()
        if (text.isEmpty()) return null
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val name = sequenceOf("name", "tool_name", "tool", "recipient")
            .mapNotNull { key -> (obj[key] as? JsonPrimitive)?.contentOrNull }
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: return null
        val arguments = obj["arguments"] ?: obj["parameters"] ?: obj["args"] ?: obj["input"]
        val argumentsText = when (arguments) {
            null -> "{}"
            is JsonPrimitive -> arguments.content
            else -> arguments.toString()
        }.trim().ifBlank { "{}" }
        return DeepSeekToolCall(name = name, arguments = argumentsText)
    }

    /** 解析一层封装里的全部调用：DSML / Anthropic 风格的 invoke 块，或单个 JSON 对象。 */
    fun parseCalls(block: String, json: Json): List<DeepSeekToolCall> {
        val invokes = parseInvokes(block, json)
        if (invokes.isNotEmpty()) return invokes
        return listOfNotNull(parseBlock(block, json))
    }

    /**
     * `<｜DSML｜invoke name="tool"><｜DSML｜parameter name="k" string="true">v</…></…>`。
     * `string="false"` 的参数是 JSON（数字、布尔、对象），其余保持原始字符串。
     */
    private fun parseInvokes(block: String, json: Json): List<DeepSeekToolCall> =
        INVOKE.findAll(block).mapNotNull { match ->
            val name = nameAttribute(match.groupValues[1]) ?: return@mapNotNull null
            val arguments: JsonObject = buildJsonObject {
                PARAMETER.findAll(match.groupValues[2]).forEach { parameter ->
                    val attributes = parameter.groupValues[1]
                    val key = nameAttribute(attributes) ?: return@forEach
                    val raw = parameter.groupValues[2].trim()
                    val isString = STRING_ATTRIBUTE.find(attributes)?.groupValues?.get(1)?.trim() != "false"
                    put(
                        key,
                        if (isString) JsonPrimitive(raw) else jsonPrimitiveOrString(raw, json),
                    )
                }
            }
            DeepSeekToolCall(name = name, arguments = arguments.toString())
        }.toList()

    private fun jsonPrimitiveOrString(raw: String, json: Json): JsonPrimitive {
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        return element as? JsonPrimitive ?: JsonPrimitive(raw)
    }

    private fun nameAttribute(attributes: String): String? =
        NAME_ATTRIBUTE.find(attributes)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun String.removeFence(): String {
        if (!startsWith("```")) return this
        val body = removePrefix("```").removePrefix("json").removePrefix("JSON")
        return body.substringBeforeLast("```", body)
    }

    private const val TAG_PREFIX = """<[^<>]{0,12}"""

    private val INVOKE =
        Regex("""${TAG_PREFIX}invoke\b([^>]*)>(.*?)</[^<>]{0,12}invoke>""", RegexOption.DOT_MATCHES_ALL)
    private val PARAMETER =
        Regex("""${TAG_PREFIX}parameter\b([^>]*)>(.*?)</[^<>]{0,12}parameter>""", RegexOption.DOT_MATCHES_ALL)
    private val NAME_ATTRIBUTE = Regex("""name\s*=\s*"([^"]*)"""")
    private val STRING_ATTRIBUTE = Regex("""string\s*=\s*"([^"]*)"""")
}

/**
 * 流式正文里的调用块切分器：正文照常逐字下发，遇到调用块就把它扣住，
 * 流结束时交给 [toolCalls]；标记被拆在两次增量之间也能正确识别。
 */
internal class DeepSeekToolCallSplitter(
    private val json: Json,
) {
    private val pending = StringBuilder()
    private val block = StringBuilder()
    private var active: DeepSeekToolWrapper? = null

    private val parsedCalls = mutableListOf<DeepSeekToolCall>()

    val toolCalls: List<DeepSeekToolCall> get() = parsedCalls

    /** 返回本次增量里可以安全当作正文下发的文本（可能为空）。 */
    fun push(delta: String): String {
        if (delta.isEmpty()) return ""
        pending.append(delta)
        val out = StringBuilder()
        while (true) {
            val current = active
            if (current != null) {
                val end = pending.indexOf(current.close)
                if (end < 0) return out.toString()
                block.append(pending, 0, end)
                pending.delete(0, end + current.close.length)
                consumeBlock(current, block.toString(), out)
                block.clear()
                active = null
                continue
            }
            val start = findOpen(pending)
            if (start == null) {
                val hold = markerSuffix(pending)
                out.append(pending, 0, pending.length - hold)
                pending.delete(0, pending.length - hold)
                return out.toString()
            }
            out.append(pending, 0, start.first)
            pending.delete(0, start.first + start.second.open.length)
            active = start.second
        }
    }

    /** 冲刷结束时残留的正文；未闭合的调用块也按正文回退。 */
    fun finish(): String {
        val out = StringBuilder()
        val current = active
        if (current != null) {
            out.append(current.open).append(pending)
            pending.clear()
            block.clear()
            active = null
            return out.toString()
        }
        out.append(pending)
        pending.clear()
        return out.toString()
    }

    private fun consumeBlock(wrapper: DeepSeekToolWrapper, content: String, out: StringBuilder) {
        val calls = DeepSeekToolProtocol.parseCalls(content, json)
        if (calls.isNotEmpty()) {
            parsedCalls += calls
        } else {
            out.append(wrapper.open).append(content).append(wrapper.close)
        }
    }

    private fun findOpen(buffer: CharSequence): Pair<Int, DeepSeekToolWrapper>? {
        var best: Pair<Int, DeepSeekToolWrapper>? = null
        DeepSeekToolProtocol.WRAPPERS.forEach { wrapper ->
            val index = buffer.indexOf(wrapper.open)
            if (index < 0) return@forEach
            val current = best
            if (current == null || index < current.first ||
                (index == current.first && wrapper.open.length > current.second.open.length)
            ) {
                best = index to wrapper
            }
        }
        return best
    }

    private fun markerSuffix(buffer: CharSequence): Int {
        val max = minOf(buffer.length, DeepSeekToolProtocol.WRAPPERS.maxOf { it.open.length } - 1)
        for (length in max downTo 1) {
            for (wrapper in DeepSeekToolProtocol.WRAPPERS) {
                if (length <= wrapper.open.length &&
                    buffer.regionMatches(buffer.length - length, wrapper.open, 0, length)
                ) {
                    return length
                }
            }
        }
        return 0
    }
}
