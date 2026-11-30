package me.rerere.rikkahub.data.deepseek

import org.junit.Assert.assertEquals
import org.junit.Test

class DeepSeekSignInTokenTest {
    @Test
    fun `plain token survives both json layers`() {
        assertEquals(
            "eyJhbGciOiJIUzI1NiJ9.payload.sig",
            DeepSeekSignInToken.extract("\"eyJhbGciOiJIUzI1NiJ9.payload.sig\"")
        )
    }

    @Test
    fun `localStorage value wrapper is unwrapped`() {
        assertEquals(
            "eyJhbGciOiJIUzI1NiJ9.payload.sig",
            DeepSeekSignInToken.extract(
                "\"{\\\"value\\\":\\\"eyJhbGciOiJIUzI1NiJ9.payload.sig\\\",\\\"__version\\\":\\\"0\\\"}\""
            ),
        )
    }

    @Test
    fun `logged out page yields empty token`() {
        assertEquals("", DeepSeekSignInToken.extract("null"))
        assertEquals("", DeepSeekSignInToken.extract("\"\""))
        assertEquals("", DeepSeekSignInToken.extract(null))
    }

    @Test
    fun `cookie header keeps only deepseek session cookies`() {
        assertEquals(
            "ds_session_id=abc; smidV2=xyz",
            DeepSeekSignInToken.cookieHeader("_ga=1; ds_session_id=abc; intercom=2; smidV2=xyz"),
        )
        assertEquals("", DeepSeekSignInToken.cookieHeader(null))
    }

    @Test
    fun `cookie names are extracted for expiry`() {
        assertEquals(
            listOf("ds_session_id", "smidV2", "__cf_bm"),
            DeepSeekSignInToken.cookieNames("ds_session_id=abc; smidV2=xyz; __cf_bm=q=1"),
        )
        assertEquals(emptyList<String>(), DeepSeekSignInToken.cookieNames(null))
        assertEquals(emptyList<String>(), DeepSeekSignInToken.cookieNames(""))
    }
}
