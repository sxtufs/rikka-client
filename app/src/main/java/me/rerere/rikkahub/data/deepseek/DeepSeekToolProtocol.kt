package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool

internal data class DeepSeekToolCall(
    val name: String,
    val arguments: String,
)

/**
 * chat.deepseek.com 的网页接口没有原生工具调用，只有一段 prompt 进、一段文本出。
 * 这里定义一套固定标记的文本协议：工具定义写进系统提示词，模型在正文里用 `<tool_call>` 块声明调用，
 * [DeepSeekProvider] 再把正文里的块解析成 [me.rerere.ai.ui.StreamChunk.ToolCallStart] 等分片交给 AgentLoop 执行。
 */
internal object DeepSeekToolProtocol {
    const val OPEN = "<tool_call>"
    const val CLOSE = "</tool_call>"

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

    private fun String.removeFence(): String {
        if (!startsWith("```")) return this
        val body = removePrefix("```").removePrefix("json").removePrefix("JSON")
        return body.substringBeforeLast("```", body)
    }
}

/**
 * 流式正文里的 `<tool_call>` 切分器：正文照常逐字下发，遇到调用块就把它扣住，
 * 流结束时交给 [toolCalls]；标记被拆在两次增量之间也能正确识别。
 */
internal class DeepSeekToolCallSplitter(
    private val json: Json,
) {
    private val pending = StringBuilder()
    private val block = StringBuilder()
    private var insideCall = false

    private val parsedCalls = mutableListOf<DeepSeekToolCall>()

    val toolCalls: List<DeepSeekToolCall> get() = parsedCalls

    /** 返回本次增量里可以安全当作正文下发的文本（可能为空）。 */
    fun push(delta: String): String {
        if (delta.isEmpty()) return ""
        pending.append(delta)
        val out = StringBuilder()
        while (true) {
            if (insideCall) {
                val end = pending.indexOf(DeepSeekToolProtocol.CLOSE)
                if (end < 0) return out.toString()
                block.append(pending, 0, end)
                pending.delete(0, end + DeepSeekToolProtocol.CLOSE.length)
                consumeBlock(block.toString(), out)
                block.clear()
                insideCall = false
                continue
            }
            val start = pending.indexOf(DeepSeekToolProtocol.OPEN)
            if (start < 0) {
                val hold = markerSuffix(pending)
                out.append(pending, 0, pending.length - hold)
                pending.delete(0, pending.length - hold)
                return out.toString()
            }
            out.append(pending, 0, start)
            pending.delete(0, start + DeepSeekToolProtocol.OPEN.length)
            insideCall = true
        }
    }

    /** 冲刷结束时残留的正文；未闭合的调用块也按正文回退。 */
    fun finish(): String {
        val out = StringBuilder()
        if (insideCall) {
            out.append(DeepSeekToolProtocol.OPEN).append(pending)
            pending.clear()
            block.clear()
            insideCall = false
            return out.toString()
        }
        out.append(pending)
        pending.clear()
        return out.toString()
    }

    private fun consumeBlock(content: String, out: StringBuilder) {
        val call = DeepSeekToolProtocol.parseBlock(content, json)
        if (call != null) {
            parsedCalls += call
        } else {
            out.append(DeepSeekToolProtocol.OPEN).append(content).append(DeepSeekToolProtocol.CLOSE)
        }
    }

    private fun markerSuffix(buffer: CharSequence): Int {
        val max = minOf(buffer.length, DeepSeekToolProtocol.OPEN.length - 1)
        for (length in max downTo 1) {
            if (buffer.regionMatches(buffer.length - length, DeepSeekToolProtocol.OPEN, 0, length)) {
                return length
            }
        }
        return 0
    }
}
