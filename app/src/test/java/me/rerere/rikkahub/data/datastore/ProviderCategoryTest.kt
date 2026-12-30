package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertNotEquals
import org.junit.Test

class ProviderCategoryTest {
    @Test
    fun `built-in providers have explicit categories`() {
        DEFAULT_PROVIDERS.forEach {
            assertNotEquals(it.name, ProviderCategory.CUSTOM, it.category)
        }
    }
}
