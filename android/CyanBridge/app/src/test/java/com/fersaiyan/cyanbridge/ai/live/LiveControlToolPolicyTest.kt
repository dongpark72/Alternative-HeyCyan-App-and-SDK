package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Live device tools: which glasses/families get them, that a `direct` setup really carries the
 * declarations to Google, and the `{"ok":…}` answer shape the model reads back.
 */
@RunWith(RobolectricTestRunner::class)
class LiveControlToolPolicyTest {
    private val glassesTools = listOf(
        GeminiLiveTools.TAKE_PHOTO,
        GeminiLiveTools.START_VIDEO,
        GeminiLiveTools.STOP_VIDEO,
        GeminiLiveTools.START_AUDIO,
        GeminiLiveTools.STOP_AUDIO,
        GeminiLiveTools.LOOK_AT_VIEW,
    )
    private val phoneTools = listOf(
        GeminiLiveTools.VOLUME_UP,
        GeminiLiveTools.VOLUME_DOWN,
        GeminiLiveTools.MEDIA_NEXT,
        GeminiLiveTools.MEDIA_PREVIOUS,
        GeminiLiveTools.MEDIA_PLAY_PAUSE,
    )

    @Test
    fun `a connected cy03 or heycyan link gets every control, volume and media keys always`() {
        for (device in listOf(DeviceClass.EYEVUE, DeviceClass.HEY_CYAN)) {
            val tools = LiveControlToolPolicy.tools(device, glassesConnected = true)
            assertTrue("$device phone tools", tools.containsAll(phoneTools))
            assertTrue("$device glasses tools", tools.containsAll(glassesTools))
            assertEquals(11, tools.size)
        }
        // Volume and media keys reach the paired glasses over A2DP even before the BLE link is up,
        // so they stay declared without a connection.
        assertEquals(phoneTools, LiveControlToolPolicy.tools(DeviceClass.EYEVUE, glassesConnected = false))
        // A family without an app-side shutter is never offered the glasses buttons.
        assertEquals(phoneTools, LiveControlToolPolicy.tools(DeviceClass.META_RAYBAN, glassesConnected = true))
        assertEquals(phoneTools, LiveControlToolPolicy.tools(DeviceClass.MENTRA_LIVE, glassesConnected = true))
    }

    @Test
    fun `tool names map to glasses actions and only known names are handled`() {
        assertEquals(GlassesControlAction.TAKE_PHOTO, LiveControlToolPolicy.glassesAction("take_photo"))
        assertEquals(GlassesControlAction.START_VIDEO, LiveControlToolPolicy.glassesAction("start_video"))
        assertEquals(GlassesControlAction.STOP_VIDEO, LiveControlToolPolicy.glassesAction("stop_video"))
        assertEquals(GlassesControlAction.START_AUDIO, LiveControlToolPolicy.glassesAction("start_audio"))
        assertEquals(GlassesControlAction.STOP_AUDIO, LiveControlToolPolicy.glassesAction("stop_audio"))
        assertNull(LiveControlToolPolicy.glassesAction("volume_up"))
        assertNull("the view photo is answered by the Live session itself", LiveControlToolPolicy.glassesAction("look_at_view"))
        assertNull(LiveControlToolPolicy.glassesAction("phone_task"))

        for (name in glassesTools + phoneTools) assertTrue("$name handled", LiveControlToolPolicy.handles(name))
        assertFalse(LiveControlToolPolicy.handles("end_session"))
        assertFalse(LiveControlToolPolicy.handles("delete_everything"))
    }

    @Test
    fun `every control is declared with a description and no parameters`() {
        val declarations = GeminiLiveTools.declarations(glassesTools + phoneTools)!!
        val functions = declarations.getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(11, functions.length())
        val names = (0 until functions.length()).map { functions.getJSONObject(it).getString("name") }
        assertEquals(glassesTools + phoneTools, names)
        for (name in names) {
            val declaration = (0 until functions.length()).map { functions.getJSONObject(it) }.first { it.getString("name") == name }
            val description = declaration.getString("description")
            assertTrue("$name has a description", description.length > 40)
            assertFalse("$name takes no arguments", declaration.has("parameters"))
        }
        // Phrases the user actually says decide the call, so a Korean request is named in the text.
        assertTrue(
            functions.getJSONObject(0).getString("description").contains("사진 찍어줘"),
        )
        assertTrue(
            "the view photo names the Korean question that asks for it",
            functions.getJSONObject(5).getString("description").contains("이게 뭐야?"),
        )
        assertNull(GeminiLiveTools.declarations(emptyList()))
    }

    @Test
    fun `a direct setup carries the device tools to Google`() {
        val config = LiveTokenConfig(
            token = "",
            model = "models/gemini-3.1-flash-live-preview",
            websocketUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=k",
            expiresAtMs = Long.MAX_VALUE,
            reservationId = "direct",
            apiKey = "k",
        )
        val tools = listOf(GeminiLiveTools.END_SESSION) +
            LiveControlToolPolicy.tools(DeviceClass.EYEVUE, glassesConnected = true)
        val setup = JSONObject(
            GeminiLiveProtocol.buildSetup(config, null, "ko", "", "s", tools = tools) { "" }.json,
        ).getJSONObject("setup")
        val declared = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until declared.length()).map { declared.getJSONObject(it).getString("name") }
        assertEquals(listOf(GeminiLiveTools.END_SESSION) + glassesTools + phoneTools, names)
    }

    @Test
    fun `answers use the ok shape Gemini reads and say only what the link confirmed`() {
        val ok = LiveControlOutcome.done("Photo taken and saved on the glasses.").toResponse()
        assertEquals(true, ok.getBoolean("ok"))
        assertEquals("Photo taken and saved on the glasses.", ok.getString("message"))
        assertFalse(ok.has("error"))

        val failed = LiveControlOutcome.failed("The glasses are not connected.").toResponse()
        assertEquals(false, failed.getBoolean("ok"))
        assertEquals("The glasses are not connected.", failed.getString("error"))
        assertFalse(failed.has("message"))
    }
}
