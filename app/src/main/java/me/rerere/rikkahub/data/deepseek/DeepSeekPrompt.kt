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
    fun build(messages: List<UIMessage>, tools: List<Tool>, json: Json): String {
        val system = messages.filter { it.role == MessageRole.SYSTEM }
            .mapNotNull { it.plainText() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val turns = buildList {
            messages.forEach { message ->
                if (message.role == MessageRole.SYSTEM) return@forEach
                val prefix = when (message.role) {
                    MessageRole.USER -> "User"
                    MessageRole.ASSISTANT -> "Assistant"
                    MessageRole.TOOL -> "Tool"
                    MessageRole.SYSTEM -> return@forEach
                }
                message.plainText()?.ifBlank { null }?.let { add("$prefix: $it") }
                if (message.role == MessageRole.ASSISTANT) {
                    message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
                        add("Assistant: ${toolCallBlock(tool, json)}")
                        add("Tool result (${tool.toolName}): ${toolResultText(tool)}")
                    }
                }
            }
        }
        return buildList {
            if (system.isNotBlank()) add("System instructions:\n$system")
            if (tools.isNotEmpty()) add(DeepSeekToolProtocol.instructions(tools, json))
            addAll(turns)
            if (isEmpty()) add("Continue the conversation.")
        }.joinToString("\n\n")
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

    private fun toolResultText(tool: UIMessagePart.Tool): String {
        if (tool.output.isEmpty()) return "(not executed)"
        val text = tool.output.filterIsInstance<UIMessagePart.Text>()
            .map { it.text }
            .filter { it.isNotBlank() }
            .joinToString("\n")
        return text.ifBlank { "(no output)" }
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
