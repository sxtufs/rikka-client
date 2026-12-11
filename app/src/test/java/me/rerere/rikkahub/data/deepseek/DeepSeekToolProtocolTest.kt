package me.rerere.rikkahub.data.deepseek

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekToolProtocolTest {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val weatherTool = Tool(
        name = "mcp__phone__get_weather",
        description = "Read the current weather",
        parameters = {
            InputSchema.Obj(
                properties = JsonObject(mapOf("city" to JsonPrimitive("string"))),
                required = listOf("city"),
            )
        },
        execute = { emptyList() },
    )

    @Test
    fun `plain reply streams through unchanged`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("Hello"))
            append(splitter.push(", world"))
            append(splitter.finish())
        }
        assertEquals("Hello, world", text)
        assertTrue(splitter.toolCalls.isEmpty())
    }

    @Test
    fun `tool call block is separated from surrounding text`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(
                splitter.push(
                    """Checking now <tool_call>{"name":"mcp__phone__get_weather","arguments":{"city":"Oslo"}}</tool_call> done"""
                )
            )
            append(splitter.finish())
        }
        assertEquals("Checking now  done", text)
        assertEquals(1, splitter.toolCalls.size)
        assertEquals("mcp__phone__get_weather", splitter.toolCalls[0].name)
        assertEquals("""{"city":"Oslo"}""", splitter.toolCalls[0].arguments)
    }

    @Test
    fun `marker split across deltas is still detected`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("A <tool"))
            append(splitter.push("_call>{\"name\":\"list_files\",\"arguments\":{}}</tool"))
            append(splitter.push("_call> B"))
            append(splitter.finish())
        }
        assertEquals("A  B", text)
        assertEquals("list_files", splitter.toolCalls.single().name)
        assertEquals("{}", splitter.toolCalls.single().arguments)
    }

    @Test
    fun `several calls in one reply are all collected`() {
        val splitter = DeepSeekToolCallSplitter(json)
        splitter.push(
            """<tool_call>{"name":"a","arguments":{}}</tool_call><tool_call>{"tool":"b","parameters":{"x":1}}</tool_call>"""
        )
        splitter.finish()
        assertEquals(listOf("a", "b"), splitter.toolCalls.map { it.name })
        assertEquals("""{"x":1}""", splitter.toolCalls[1].arguments)
    }

    @Test
    fun `fenced json inside the block is unwrapped`() {
        val splitter = DeepSeekToolCallSplitter(json)
        splitter.push(
            "```<tool_call>```json\n{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.txt\"}}\n```</tool_call>"
        )
        splitter.finish()
        assertEquals("read_file", splitter.toolCalls.single().name)
        assertEquals("""{"path":"a.txt"}""", splitter.toolCalls.single().arguments)
    }

    @Test
    fun `unterminated block falls back to plain text`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("Look <tool_call>{\"name\":\"x\""))
            append(splitter.finish())
        }
        assertEquals("Look <tool_call>{\"name\":\"x\"", text)
        assertTrue(splitter.toolCalls.isEmpty())
    }

    @Test
    fun `partial marker at end of stream is kept`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("value <tool"))
            append(splitter.finish())
        }
        assertEquals("value <tool", text)
    }

    @Test
    fun `invalid block is kept as text`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("x <tool_call>not json</tool_call> y"))
            append(splitter.finish())
        }
        assertEquals("x <tool_call>not json</tool_call> y", text)
        assertTrue(splitter.toolCalls.isEmpty())
    }

    @Test
    fun `instructions carry the tool schema`() {
        val instructions = DeepSeekToolProtocol.instructions(listOf(weatherTool), json)
        assertTrue(instructions.contains("mcp__phone__get_weather"))
        assertTrue(instructions.contains("Read the current weather"))
        assertTrue(instructions.contains("\\\"city\\\"") || instructions.contains("\"city\""))
        assertTrue(instructions.contains(DeepSeekToolProtocol.OPEN))
    }

    @Test
    fun `parseBlock rejects a block without a name`() {
        assertNull(DeepSeekToolProtocol.parseBlock("""{"arguments":{}}""", json))
    }

    @Test
    fun `dsml tool_calls block with several invokes is parsed`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("On it.\n"))
            append(
                splitter.push(
                    "<\uFF5CDSML\uFF5Ctool_calls>" +
                        "<\uFF5CDSML\uFF5Cinvoke name=\"mcp__phone__get_weather\">" +
                        "<\uFF5CDSML\uFF5Cparameter name=\"city\" string=\"true\">Oslo</\uFF5CDSML\uFF5Cparameter>" +
                        "</\uFF5CDSML\uFF5Cinvoke>" +
                        "<\uFF5CDSML\uFF5Cinvoke name=\"list_files\">" +
                        "<\uFF5CDSML\uFF5Cparameter name=\"limit\" string=\"false\">20</\uFF5CDSML\uFF5Cparameter>" +
                        "</\uFF5CDSML\uFF5Cinvoke>" +
                        "</\uFF5CDSML\uFF5Ctool_calls>"
                )
            )
            append(splitter.finish())
        }
        assertEquals("On it.\n", text)
        assertEquals(listOf("mcp__phone__get_weather", "list_files"), splitter.toolCalls.map { it.name })
        assertEquals("""{"city":"Oslo"}""", splitter.toolCalls[0].arguments)
        assertEquals("""{"limit":20}""", splitter.toolCalls[1].arguments)
    }

    @Test
    fun `ascii dsml markers are accepted too`() {
        val splitter = DeepSeekToolCallSplitter(json)
        splitter.push(
            "<|DSML|function_calls><|DSML|invoke name=\"read_file\">" +
                "<|DSML|parameter name=\"path\">a.txt</|DSML|parameter>" +
                "</|DSML|invoke></|DSML|function_calls>"
        )
        splitter.finish()
        assertEquals("read_file", splitter.toolCalls.single().name)
        assertEquals("""{"path":"a.txt"}""", splitter.toolCalls.single().arguments)
    }

    @Test
    fun `anthropic style function_calls block is parsed`() {
        val splitter = DeepSeekToolCallSplitter(json)
        splitter.push(
            "<function_calls><invoke name=\"web_search\">" +
                "<parameter name=\"query\">kotlin</parameter>" +
                "<parameter name=\"max\" string=\"false\">5</parameter>" +
                "</invoke></function_calls>"
        )
        splitter.finish()
        assertEquals("web_search", splitter.toolCalls.single().name)
        assertEquals("""{"query":"kotlin","max":5}""", splitter.toolCalls.single().arguments)
    }

    @Test
    fun `function_call wrapper with json body is parsed`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("<function_"))
            append(splitter.push("call>{\"name\":\"list_files\",\"arguments\":{}}</function_"))
            append(splitter.push("call>"))
            append(splitter.finish())
        }
        assertEquals("", text)
        assertEquals("list_files", splitter.toolCalls.single().name)
    }

    @Test
    fun `unterminated dsml block falls back to plain text`() {
        val splitter = DeepSeekToolCallSplitter(json)
        val text = buildString {
            append(splitter.push("Try <\uFF5CDSML\uFF5Ctool_calls><\uFF5CDSML\uFF5Cinvoke name=\"x\">"))
            append(splitter.finish())
        }
        assertTrue(text.startsWith("Try <\uFF5CDSML\uFF5Ctool_calls>"))
        assertTrue(splitter.toolCalls.isEmpty())
    }
}
