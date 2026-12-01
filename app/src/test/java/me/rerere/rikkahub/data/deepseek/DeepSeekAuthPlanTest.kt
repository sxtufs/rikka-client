package me.rerere.rikkahub.data.deepseek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DeepSeekAuthPlanTest {
    @Test
    fun `exchanged token is refreshed before falling back to the raw userToken`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.EXCHANGED)

        assertEquals(3, plan.size)
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, false), plan.step(0))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(1))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(2))
    }

    @Test
    fun `raw userToken is tried first once it has proved to work`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.RAW)

        assertEquals(2, plan.size)
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(0))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(1))
    }

    @Test
    fun `step index outside the plan clamps to a real attempt`() {
        val plan = DeepSeekAuthPlan(DeepSeekAuthMode.RAW)

        assertEquals(plan.step(1), plan.step(5))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.RAW, false), plan.step(-1))
        assertEquals(DeepSeekAuthPlan.Step(DeepSeekAuthMode.EXCHANGED, true), plan.step(5))
    }
}
