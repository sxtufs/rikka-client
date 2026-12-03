package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekToolDisclosureTest {
    private val json = Json

    private fun tool(name: String, description: String = "Does $name things. More detail.") = Tool(
        name = name,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject { put("path", JsonPrimitive("string")) },
                required = listOf("path"),
            )
        },
        execute = { emptyList() },
    )

    private fun tools(count: Int) = (1..count).map { tool("tool_$it") }

    private fun loadToolsOf(count: Int): Tool =
        DeepSeekToolDisclosure.disclose(tools(count), json)
            .first { it.name == DeepSeekToolDisclosure.TOOL_NAME }

    private fun UIMessagePart.Text.text() = this.text

    @Test
    fun `disclosure starts only above the threshold`() {
        assertFalse(DeepSeekToolDisclosure.appliesTo(tools(DeepSeekToolDisclosure.MIN_TOOLS)))
        assertTrue(DeepSeekToolDisclosure.appliesTo(tools(DeepSeekToolDisclosure.MIN_TOOLS + 1)))
    }

    @Test
    fun `small tool lists stay untouched`() {
        val original = tools(DeepSeekToolDisclosure.MIN_TOOLS)
        assertEquals(original, DeepSeekToolDisclosure.disclose(original, json))
    }

    @Test
    fun `large tool lists get a load_tools tool`() {
        val original = tools(DeepSeekToolDisclosure.MIN_TOOLS + 1)
        val disclosed = DeepSeekToolDisclosure.disclose(original, json)
        assertEquals(original.size + 1, disclosed.size)
        assertEquals(DeepSeekToolDisclosure.TOOL_NAME, disclosed.last().name)
    }

    @Test
    fun `index has one sorted line per tool with a short description`() {
        val index = DeepSeekToolDisclosure.indexLines(listOf(tool("zeta"), tool("alpha")))
        assertEquals(
            listOf("- alpha — Does alpha things", "- zeta — Does zeta things"),
            index.lines(),
        )
    }

    @Test
    fun `load_tools returns the full definition of the requested tool`() = runBlocking {
        val loadTools = loadToolsOf(DeepSeekToolDisclosure.MIN_TOOLS + 1)
        val output = loadTools.execute(
            buildJsonObject { put("names", buildJsonArray { add(JsonPrimitive("tool_3")) }) }
        )
        val definition = json.parseToJsonElement((output.single() as UIMessagePart.Text).text()).jsonObject
        assertEquals("tool_3", definition["name"]?.jsonPrimitive?.content)
        assertEquals(
            "path",
            definition["parameters"]!!.jsonObject["properties"]!!.jsonObject.keys.single(),
        )
    }

    @Test
    fun `load_tools reports unknown names instead of failing`() = runBlocking {
        val loadTools = loadToolsOf(DeepSeekToolDisclosure.MIN_TOOLS + 1)
        val output = loadTools.execute(
            buildJsonObject { put("names", buildJsonArray { add(JsonPrimitive("nope")) }) }
        )
        val text = (output.single() as UIMessagePart.Text).text()
        assertTrue(text.startsWith("Unknown tool: nope"))
        assertTrue(text.contains("tool_1"))
    }

    @Test
    fun `definitions keeps only the tools that exist`() {
        val text = DeepSeekToolDisclosure.definitions(
            tools(DeepSeekToolDisclosure.MIN_TOOLS + 1),
            listOf("tool_1", "nope", "tool_2"),
            json,
        )
        assertEquals(
            listOf("tool_1", "tool_2"),
            text.lines().map { json.parseToJsonElement(it).jsonObject["name"]!!.jsonPrimitive.content },
        )
    }
}
