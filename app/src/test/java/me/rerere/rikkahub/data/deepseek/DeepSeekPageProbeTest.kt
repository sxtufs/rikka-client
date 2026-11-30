package me.rerere.rikkahub.data.deepseek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekPageProbeTest {
    @Test
    fun `parses a loaded page with token`() {
        val raw = "\"{\\\"token\\\":\\\"jwt-abc\\\",\\\"title\\\":\\\"DeepSeek\\\",\\\"text\\\":120,\\\"waf\\\":false}\""
        val state = DeepSeekPageProbe.parse(raw)
        assertEquals("jwt-abc", state.token)
        assertEquals("DeepSeek", state.title)
        assertEquals(120, state.textLength)
        assertFalse(state.wafChallenge)
        assertFalse(state.needsReload)
    }

    @Test
    fun `detects the aws waf challenge page`() {
        val raw = "\"{\\\"token\\\":\\\"\\\",\\\"title\\\":\\\"\\\",\\\"text\\\":0,\\\"waf\\\":true,\\\"form\\\":false}\""
        val state = DeepSeekPageProbe.parse(raw)
        assertTrue(state.wafChallenge)
        assertTrue(state.needsReload)
        assertTrue(state.isBlank)
        assertTrue(state.humanCheck)
    }

    @Test
    fun `human verification wall without waf marker is still a human check`() {
        val raw = "\"{\\\"token\\\":\\\"\\\",\\\"title\\\":\\\"Let's confirm you are human\\\",\\\"text\\\":340,\\\"waf\\\":false,\\\"form\\\":false}\""
        val state = DeepSeekPageProbe.parse(raw)
        assertFalse(state.needsReload)
        assertTrue(state.humanCheck)
        assertFalse(state.loginForm)
    }

    @Test
    fun `rendered login form is usable`() {
        val raw = "\"{\\\"token\\\":\\\"\\\",\\\"title\\\":\\\"DeepSeek\\\",\\\"text\\\":90,\\\"waf\\\":false,\\\"form\\\":true}\""
        val state = DeepSeekPageProbe.parse(raw)
        assertTrue(state.loginForm)
        assertFalse(state.humanCheck)
        assertFalse(state.needsReload)
    }

    @Test
    fun `blank render without waf marker still needs a reload`() {
        val state = DeepSeekPageProbe.parse("\"{\\\"token\\\":\\\"\\\",\\\"title\\\":\\\"\\\",\\\"text\\\":0,\\\"waf\\\":false}\"")
        assertFalse(state.wafChallenge)
        assertTrue(state.needsReload)
    }

    @Test
    fun `empty or failed javascript result is blank`() {
        val state = DeepSeekPageProbe.parse("null")
        assertEquals("", state.token)
        assertTrue(state.needsReload)
    }
}
