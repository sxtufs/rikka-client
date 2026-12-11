package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekPromptTest {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val listFilesTool = Tool(
        name = "list_files",
        description = "List files in the workspace",
        parameters = { InputSchema.Obj(properties = kotlinx.serialization.json.JsonObject(emptyMap())) },
        execute = { emptyList() },
    )

    @Test
    fun `system prompt and tool schema are included when tools are enabled`() {
        val prompt = DeepSeekPrompt.build(
            messages = listOf(
                UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("Be terse."))),
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("list my files"))),
            ),
            tools = listOf(listFilesTool),
            json = json,
        )
        assertTrue(prompt.contains("System instructions:\nBe terse."))
        assertTrue(prompt.contains("Tool calling:"))
        assertTrue(prompt.contains("list_files"))
        assertTrue(prompt.contains("User: list my files"))
        assertTrue(prompt.contains("{\"name\": \"tool_name\""))
    }

    @Test
    fun `no tool section when no tools are enabled`() {
        val prompt = DeepSeekPrompt.build(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))),
            tools = emptyList(),
            json = json,
        )
        assertFalse(prompt.contains("Tool calling:"))
    }

    @Test
    fun `previous tool call and its result stay in the transcript`() {
        val prompt = DeepSeekPrompt.build(
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("list my files"))),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call-1",
                            toolName = "list_files",
                            input = """{"dir":"/tmp"}""",
                            output = listOf(UIMessagePart.Text("a.txt\nb.txt")),
                        )
                    ),
                ),
            ),
            tools = listOf(listFilesTool),
            json = json,
        )
        assertTrue(prompt.contains("""<tool_call>{"name":"list_files","arguments":{"dir":"/tmp"}}</tool_call>"""))
        assertTrue(prompt.contains("Tool result (list_files): a.txt"))
    }

    @Test
    fun `unexecuted tool call is marked as not executed`() {
        val prompt = DeepSeekPrompt.build(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Tool(toolCallId = "c", toolName = "list_files", input = "{}")),
                ),
            ),
            tools = listOf(listFilesTool),
            json = json,
        )
        assertTrue(prompt.contains("Tool result (list_files): (not executed)"))
    }

    @Test
    fun `many tools are listed by index and schemas load on demand`() {
        val tools = (1..DeepSeekToolDisclosure.MIN_TOOLS + 1).map { tool("tool_$it") }
        val prompt = DeepSeekPrompt.build(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("go")))),
            tools = DeepSeekToolDisclosure.disclose(tools, json),
            json = json,
        )
        assertTrue(prompt.contains("- tool_1 — Does tool_1 things"))
        assertTrue(prompt.contains("\"name\":\"${DeepSeekToolDisclosure.TOOL_NAME}\""))
        assertFalse(prompt.contains("\"name\":\"tool_1\""))
    }

    @Test
    fun `few tools keep their full schemas`() {
        val tools = (1..DeepSeekToolDisclosure.MIN_TOOLS).map { tool("tool_$it") }
        val prompt = DeepSeekPrompt.build(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("go")))),
            tools = DeepSeekToolDisclosure.disclose(tools, json),
            json = json,
        )
        assertTrue(prompt.contains("\"name\":\"tool_1\""))
        assertFalse(prompt.contains("\"name\":\"${DeepSeekToolDisclosure.TOOL_NAME}\""))
    }

    @Test
    fun `oversized tool output is truncated with a note`() {
        val kept = "a".repeat(DeepSeekPrompt.MAX_TOOL_RESULT_CHARS)
        val prompt = DeepSeekPrompt.build(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "c",
                            toolName = "read_file",
                            input = "{}",
                            output = listOf(UIMessagePart.Text(kept + "b".repeat(100))),
                        )
                    ),
                ),
            ),
            tools = listOf(listFilesTool),
            json = json,
        )
        assertTrue(prompt.contains(kept))
        assertFalse(prompt.contains(kept + "b"))
        assertTrue(prompt.contains("[Output truncated: 100 more characters."))
    }

    private fun tool(name: String) = Tool(
        name = name,
        description = "Does $name things.",
        parameters = { InputSchema.Obj(properties = kotlinx.serialization.json.JsonObject(emptyMap())) },
        execute = { emptyList() },
    )

    @Test
    fun `empty conversation still produces a usable prompt`() {
        assertTrue(DeepSeekPrompt.build(emptyList(), emptyList(), json).isNotBlank())
    }

    @Test
    fun `total tool output for one turn is capped`() {
        val messages = (1..4).map { index ->
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "c$index",
                        toolName = "read_file",
                        input = "{}",
                        output = listOf(
                            UIMessagePart.Text("r$index-" + "a".repeat(DeepSeekPrompt.MAX_TOOL_RESULT_CHARS - 4))
                        ),
                    )
                ),
            )
        }
        val prompt = DeepSeekPrompt.build(messages, emptyList(), json)
        assertTrue(prompt.contains("r1-"))
        assertTrue(prompt.contains("r3-"))
        assertFalse(prompt.contains("r4-"))
        assertTrue(prompt.contains("[Output omitted: the tool output budget for this turn is used up]"))
    }

    @Test
    fun `cold prompt drops the middle of an oversized transcript`() {
        val messages = buildList {
            add(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("first task " + "x".repeat(1000))))
            )
            (1..30).forEach { index ->
                add(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Text("msg-${"%02d".format(index)}-" + "y".repeat(1000))),
                    )
                )
            }
        }
        val prompt = DeepSeekPrompt.build(messages, emptyList(), json, maxTranscriptChars = 6_000)
        assertTrue(prompt.contains("first task"))
        assertTrue(prompt.contains("msg-30-"))
        assertTrue(prompt.contains("[Earlier turns omitted:"))
        assertFalse(prompt.contains("msg-05-"))
        assertTrue(prompt.length < 12_000)
    }

    @Test
    fun `transcript under the cap keeps every turn`() {
        val messages = (1..5).map { index ->
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("msg-$index body")))
        }
        val prompt = DeepSeekPrompt.build(messages, emptyList(), json, maxTranscriptChars = 6_000)
        (1..5).forEach { assertTrue(prompt.contains("msg-$it body")) }
        assertFalse(prompt.contains("[Earlier turns omitted:"))
    }

    @Test
    fun `session is reused only when the new prompt extends the sent one`() {
        val sent = DeepSeekPrompt.build(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))),
            tools = emptyList(),
            json = json,
        )
        val cached = DeepSeekCachedSession(
            sessionId = "s1",
            parentMessageId = "42",
            sentPrompt = sent,
            updatedAt = 0L,
        )
        assertTrue(canReuseSession(cached, "$sent\n\nUser: again"))
        // 同一条 prompt 再发一次不算延伸，要新建会话发完整历史
        assertFalse(canReuseSession(cached, sent))
        // 用户改了历史后的 prompt 不是延伸
        assertFalse(canReuseSession(cached, "System instructions:\nedited\n\nUser: hi"))
        // 没有上一轮回复 id 或没有缓存时不能复用
        assertFalse(canReuseSession(cached.copy(parentMessageId = null), "$sent\nmore"))
        assertFalse(canReuseSession(null, "$sent\nmore"))
    }
}
