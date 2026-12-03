package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * DeepSeek 的网页接口把工具定义整段写进 prompt，工具一多（MCP、技能、工作区）每轮都要重发几十 KB，
 * 既吃上下文又让会话前缀不稳定、无法复用。
 *
 * 工具超过 [MIN_TOOLS] 个时只列一行索引（名字 + 一句说明），再附一个 [TOOL_NAME] 工具；
 * 模型真正要用某个工具时先调用它拿到完整参数定义，定义随后以工具结果的形式留在对话里。
 * 少于阈值时索引加加载器反而更贵，保持原样全量下发。
 */
internal object DeepSeekToolDisclosure {
    const val TOOL_NAME = "load_tools"
    const val MIN_TOOLS = 10

    private const val INDEX_DESCRIPTION_CHARS = 120

    fun appliesTo(tools: List<Tool>): Boolean = realTools(tools).size > MIN_TOOLS

    /** 需要按需下发时追加 [TOOL_NAME]（AgentLoop 靠它执行模型发出的调用），否则原样返回。 */
    fun disclose(tools: List<Tool>, json: Json): List<Tool> =
        if (!appliesTo(tools)) {
            tools
        } else {
            tools + loadToolsTool(realTools(tools), json)
        }

    /** 一行一个工具，按名字排序，保证同一组工具每轮生成的 prompt 前缀一致。 */
    fun indexLines(tools: List<Tool>): String = realTools(tools)
        .sortedBy { it.name }
        .joinToString("\n") { "- ${it.name} — ${firstSentence(it.description)}" }

    fun definition(tool: Tool, json: Json): String {
        val schema = json.encodeToJsonElement(tool.parameters() ?: InputSchema.Obj(JsonObject(emptyMap())))
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(tool.name),
                "description" to JsonPrimitive(tool.description),
                "parameters" to schema,
            )
        ).toString()
    }

    fun definitions(tools: List<Tool>, names: List<String>, json: Json): String {
        val available = realTools(tools).associateBy { it.name }
        val requested = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (requested.isEmpty()) {
            return "No tool names given. Known tools: ${available.keys.sorted().joinToString(", ")}"
        }
        val found = requested.mapNotNull { available[it] }
        if (found.isEmpty()) {
            return "Unknown tool: ${requested.joinToString(", ")}. " +
                "Known tools: ${available.keys.sorted().joinToString(", ")}"
        }
        return found.joinToString("\n") { definition(it, json) }
    }

    private fun loadToolsTool(tools: List<Tool>, json: Json): Tool = Tool(
        name = TOOL_NAME,
        description = "Return the full parameter schema for tools named in the tool index. " +
            "Call it before using a tool whose arguments are not listed.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put(
                        "names",
                        buildJsonObject {
                            put("type", "array")
                            put("items", buildJsonObject { put("type", "string") })
                            put("description", "Tool names to load")
                        }
                    )
                },
                required = listOf("names"),
            )
        },
    ) { input ->
        val names = runCatching { requestedNames(input.toString(), json) }.getOrDefault(emptyList())
        listOf(UIMessagePart.Text(definitions(tools, names, json)))
    }

    private fun requestedNames(input: String, json: Json): List<String> {
        val names = runCatching { json.parseToJsonElement(input).jsonObject["names"] }.getOrNull()
            ?: return emptyList()
        return when (names) {
            is JsonArray -> names.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> names.contentOrNull?.let(::listOf).orEmpty()
            else -> emptyList()
        }
    }

    private fun realTools(tools: List<Tool>): List<Tool> = tools.filterNot { it.name == TOOL_NAME }

    private fun firstSentence(description: String): String =
        description.trim()
            .substringBefore("\n")
            .substringBefore(". ")
            .trimEnd('.', ' ')
            .take(INDEX_DESCRIPTION_CHARS)
}
