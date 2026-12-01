package com.fersaiyan.cyanbridge.ai.live

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A direct Live session must carry the user's key to Google exactly once, and never show it. */
@RunWith(RobolectricTestRunner::class)
class GeminiLiveDirectPrefsTest {
    @Test
    fun `the direct URL is Google's documented endpoint with the key as its query parameter`() {
        val url = GeminiLiveDirectPrefs.websocketUrl("AIzaTESTKEY123")

        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=AIzaTESTKEY123",
            url,
        )
        assertEquals("AIzaTESTKEY123", url.replaceFirst("wss://", "https://").toHttpUrl().queryParameter("key"))
    }

    @Test
    fun `a key with reserved characters survives the URL builder`() {
        val key = "AIza+/=test key"
        val url = GeminiLiveDirectPrefs.websocketUrl(key)

        assertEquals(key, url.replaceFirst("wss://", "https://").toHttpUrl().queryParameter("key"))
        assertFalse(url.contains(" "))
    }

    @Test
    fun `a blank model means the verified default and any spelling resolves to one resource name`() {
        assertEquals(GeminiLiveDirectPrefs.DEFAULT_MODEL, GeminiLiveDirectPrefs.normalizeModel(""))
        assertEquals(GeminiLiveDirectPrefs.DEFAULT_MODEL, GeminiLiveDirectPrefs.normalizeModel("   "))
        assertEquals("models/gemini-3.8-live", GeminiLiveDirectPrefs.normalizeModel("gemini-3.8-live"))
        assertEquals("models/gemini-3.8-live", GeminiLiveDirectPrefs.normalizeModel(" models/gemini-3.8-live "))
        assertEquals("models/gemini-3.1-flash-live-preview", GeminiLiveDirectPrefs.DEFAULT_MODEL)
    }

    @Test
    fun `the settings hint never shows the whole key`() {
        val key = "AIzaabcdefghijklmnopqrstuvwxyz0123456789"
        val hint = GeminiLiveDirectPrefs.maskKey(key)

        assertEquals("AIza…6789", hint)
        assertFalse(hint.contains(key))
        assertEquals("••••", GeminiLiveDirectPrefs.maskKey("short"))
        assertTrue(GeminiLiveDirectPrefs.maskKey("").isNotBlank())
    }

    @Test
    fun `the logged endpoint drops the query that carries the key`() {
        val url = GeminiLiveDirectPrefs.websocketUrl("AIzaTESTKEY123")

        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
            GeminiLiveDirectPrefs.safeEndpointLabel(url),
        )
    }
}
