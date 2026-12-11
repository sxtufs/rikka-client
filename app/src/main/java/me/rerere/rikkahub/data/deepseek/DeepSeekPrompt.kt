package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * 网页接口只收一段文本，所以整段对话（系统提示、工具定义、工具调用与结果）都要压平成 prompt。
 * 工具调用按 [DeepSeekToolProtocol] 的 `<tool_call>` 块写回，模型才能在下一轮回看自己做过什么。
 */
internal object DeepSeekPrompt {
    /** 单个工具结果写进 prompt 的上限；超出部分截断并留一句提示，避免一轮读大文件就撑爆输入。 */
    const val MAX_TOOL_RESULT_CHARS = 8_000

    /** [DeepSeekToolDisclosure.TOOL_NAME] 的返回就是工具定义本身，放宽上限但也留个边界。 */
    const val MAX_TOOL_SCHEMA_CHARS = 32_000

    /**
     * 一轮里所有工具结果加起来的上限。单个结果有上限，但一轮开八个工作区工具就是八份，
     * 整段 prompt 照样会翻倍，网页端会先回空回复再静音账号。
     */
    const val MAX_TOTAL_TOOL_RESULT_CHARS = 24_000

    /**
     * 新建网页会话时整段对话的上限。会话还在时只发新增的尾部（见 [DeepSeekSessionCache]），
     * 这里管的是隔了半小时、会话过期后要把历史整个重发一次的情形。
     */
    const val MAX_TRANSCRIPT_CHARS = 48_000

    private const val OMITTED_MARKER_RESERVE = 96

    /**
     * [maxTranscriptChars] 大于 0 时按消息边界裁掉中段历史：留第一条消息、最近的若干条，
     * 中间用一行省略标记代替。只在新建会话时用，复用会话时发的是尾部，不能再裁。
     */
    fun build(
        messages: List<UIMessage>,
        tools: List<Tool>,
        json: Json,
        maxTranscriptChars: Int = 0,
    ): String {
        val system = messages.filter { it.role == MessageRole.SYSTEM }
            .mapNotNull { it.plainText() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val budget = ToolResultBudget()
        val groups = buildList {
            messages.forEach { message ->
                if (message.role == MessageRole.SYSTEM) return@forEach
                val prefix = when (message.role) {
                    MessageRole.USER -> "User"
                    MessageRole.ASSISTANT -> "Assistant"
                    MessageRole.TOOL -> "Tool"
                    MessageRole.SYSTEM -> return@forEach
                }
                val lines = mutableListOf<String>()
                message.plainText()?.ifBlank { null }?.let { lines += "$prefix: $it" }
                if (message.role == MessageRole.ASSISTANT) {
                    message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
                        lines += "Assistant: ${toolCallBlock(tool, json)}"
                        lines += "Tool result (${tool.toolName}): ${budget.text(tool)}"
                    }
                }
                if (lines.isNotEmpty()) add(lines)
            }
        }
        val turns = trimTranscript(groups, maxTranscriptChars)
        return buildList {
            if (system.isNotBlank()) add("System instructions:\n$system")
            if (tools.isNotEmpty()) add(DeepSeekToolProtocol.instructions(tools, json))
            addAll(turns)
            if (isEmpty()) add("Continue the conversation.")
        }.joinToString("\n\n")
    }

    private fun trimTranscript(groups: List<List<String>>, limit: Int): List<String> {
        if (limit <= 0 || groups.size <= 1) return groups.flatten()
        val costs = groups.map { group -> group.sumOf { it.length + 2 } }
        if (costs.sum() <= limit) return groups.flatten()
        val head = groups.first()
        var used = costs.first() + OMITTED_MARKER_RESERVE
        val tail = ArrayDeque<List<String>>()
        var omitted = groups.size - 1
        for (index in groups.lastIndex downTo 1) {
            if (used + costs[index] > limit) break
            tail.addFirst(groups[index])
            used += costs[index]
            omitted = index - 1
        }
        return buildList {
            addAll(head)
            if (omitted > 0) {
                add("[Earlier turns omitted: $omitted messages, to stay inside the context limit]")
            }
            tail.forEach { addAll(it) }
        }
    }

    /** 一轮请求内的工具结果总额度；[DeepSeekToolDisclosure.TOOL_NAME] 的定义不占额度。 */
    private class ToolResultBudget {
        private var remaining = MAX_TOTAL_TOOL_RESULT_CHARS

        fun text(tool: UIMessagePart.Tool): String {
            if (tool.output.isEmpty()) return "(not executed)"
            val text = tool.output.filterIsInstance<UIMessagePart.Text>()
                .map { it.text }
                .filter { it.isNotBlank() }
                .joinToString("\n")
            if (text.isBlank()) return "(no output)"
            if (tool.toolName == DeepSeekToolDisclosure.TOOL_NAME) {
                return text.clip(MAX_TOOL_SCHEMA_CHARS)
            }
            if (remaining <= 0) {
                return "[Output omitted: the tool output budget for this turn is used up]"
            }
            val allowed = minOf(MAX_TOOL_RESULT_CHARS, remaining)
            remaining -= allowed
            return text.clip(allowed)
        }

        private fun String.clip(limit: Int): String {
            if (length <= limit) return this
            val omitted = length - limit
            return take(limit) +
                "\n[Output truncated: $omitted more characters. Read the rest in smaller pieces if needed.]"
        }
    }

    private fun toolCallBlock(tool: UIMessagePart.Tool, json: Json): String {
        val arguments: JsonElement = if (tool.input.isBlank()) {
            JsonObject(emptyMap())
        } else {
            runCatching { json.parseToJsonElement(tool.input) }.getOrElse { JsonPrimitive(tool.input) }
        }
        val call = buildJsonObject {
            put("name", tool.toolName)
            put("arguments", arguments)
        }
        return "${DeepSeekToolProtocol.OPEN}$call${DeepSeekToolProtocol.CLOSE}"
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
}
