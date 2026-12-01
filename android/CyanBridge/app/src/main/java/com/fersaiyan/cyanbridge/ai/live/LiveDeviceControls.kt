package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCapturePrefs
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One on-glasses button Gemini Live may press for the user. */
internal enum class GlassesControlAction { TAKE_PHOTO, START_VIDEO, STOP_VIDEO, START_AUDIO, STOP_AUDIO }

/**
 * The `response` object of a device tool call, in the shape every client tool answers with:
 * `{"ok":true,"message":"…"}` or `{"ok":false,"error":"…"}`. [detail] is written for Gemini to say
 * out loud, so it is one short sentence and never claims more than the link confirmed.
 */
internal data class LiveControlOutcome(val ok: Boolean, val detail: String) {
    fun toResponse(): JSONObject =
        if (ok) JSONObject().put("ok", true).put("message", detail)
        else JSONObject().put("ok", false).put("error", detail)

    companion object {
        fun done(message: String) = LiveControlOutcome(true, message)
        fun failed(error: String) = LiveControlOutcome(false, error)
    }
}

/**
 * Which device tools a Live session declares. The tool list is fixed when the setup frame goes out,
 * so a family is offered all of its controls together and the runtime answers "already recording"
 * instead of hiding a tool the user may need later in the same conversation.
 */
internal object LiveControlToolPolicy {
    /** Phone-side volume and media keys, which act on the route the phone plays through. */
    val PHONE_AUDIO_TOOLS: List<String> = listOf(
        GeminiLiveTools.VOLUME_UP,
        GeminiLiveTools.VOLUME_DOWN,
        GeminiLiveTools.MEDIA_NEXT,
        GeminiLiveTools.MEDIA_PREVIOUS,
        GeminiLiveTools.MEDIA_PLAY_PAUSE,
    )

    /** On-glasses camera and recorder buttons, plus the read-aloud view photo. */
    val GLASSES_CONTROLS: List<String> = listOf(
        GeminiLiveTools.TAKE_PHOTO,
        GeminiLiveTools.START_VIDEO,
        GeminiLiveTools.STOP_VIDEO,
        GeminiLiveTools.START_AUDIO,
        GeminiLiveTools.STOP_AUDIO,
        GeminiLiveTools.LOOK_AT_VIEW,
    )

    /**
     * Families whose app-side BLE camera/recorder frames this fork already sends: Eyevue (`CY 03`,
     * `TK80171`) natively and HeyCyan (`M02S`, `CY01`, `A02S`) through the vendor SDK. Other families
     * have no one-shot shutter in this app, so their sessions are not offered the glasses controls.
     */
    fun usesGlassesCommands(device: DeviceClass): Boolean =
        device == DeviceClass.EYEVUE || device == DeviceClass.HEY_CYAN

    /** Tools to declare for a session with [device] selected and its link [glassesConnected]. */
    fun tools(device: DeviceClass, glassesConnected: Boolean): List<String> = buildList {
        addAll(PHONE_AUDIO_TOOLS)
        if (glassesConnected && usesGlassesCommands(device)) addAll(GLASSES_CONTROLS)
    }

    /** The glasses action a tool name performs, or null for the phone-side tools. */
    fun glassesAction(toolName: String): GlassesControlAction? = when (toolName) {
        GeminiLiveTools.TAKE_PHOTO -> GlassesControlAction.TAKE_PHOTO
        GeminiLiveTools.START_VIDEO -> GlassesControlAction.START_VIDEO
        GeminiLiveTools.STOP_VIDEO -> GlassesControlAction.STOP_VIDEO
        GeminiLiveTools.START_AUDIO -> GlassesControlAction.START_AUDIO
        GeminiLiveTools.STOP_AUDIO -> GlassesControlAction.STOP_AUDIO
        else -> null
    }

    fun isPhoneAudioTool(toolName: String): Boolean = toolName in PHONE_AUDIO_TOOLS

    /** The AI-photo tool is answered by the Live session itself, not by [LiveGlassesControls]. */
    fun isLookAtView(toolName: String): Boolean = toolName == GeminiLiveTools.LOOK_AT_VIEW

    /** True when this build runs the tool (the glasses buttons or the phone's audio controls). */
    fun handles(toolName: String): Boolean =
        glassesAction(toolName) != null || isPhoneAudioTool(toolName) || isLookAtView(toolName)
}

/**
 * Runs a Live device tool: the on-glasses buttons over BLE (the frames the dashboard controls write,
 * so the file stays on the glasses) or the phone's media volume and transport keys.
 */
internal class LiveDeviceControls(context: Context) {
    private val appContext = context.applicationContext
    private val glasses = LiveGlassesControls(appContext)
    private val phoneAudio = LivePhoneAudio(appContext)

    /** Tool names this session may declare for the glasses the user selected right now. */
    fun tools(): List<String> = glasses.tools()

    /** Runs [toolName]; null when it is not a device tool this build knows. */
    suspend fun run(toolName: String): LiveControlOutcome? {
        LiveControlToolPolicy.glassesAction(toolName)?.let { return glasses.run(it) }
        return if (LiveControlToolPolicy.isPhoneAudioTool(toolName)) phoneAudio.run(toolName) else null
    }

    /** True when the selected glasses have a live link right now. */
    fun glassesConnected(): Boolean = glasses.connected()
}

/**
 * On-glasses camera and recorder commands. Each one reuses the exact frame the app's own dashboard
 * buttons write, so it needs no new firmware path; the AI-photo stream (`0x22 0x31` on Eyevue) is not
 * used because it sends the image to the phone instead of saving it on the glasses.
 */
internal class LiveGlassesControls(private val context: Context) {
    private val appContext = context.applicationContext

    fun tools(): List<String> {
        val device = DeviceProfileStore.selectedClass(appContext)
        return LiveControlToolPolicy.tools(device, isConnected(device))
    }

    /** True when the selected family is one we drive and its link is up. */
    fun connected(): Boolean {
        val device = DeviceProfileStore.selectedClass(appContext)
        return LiveControlToolPolicy.usesGlassesCommands(device) && isConnected(device)
    }

    private fun isConnected(device: DeviceClass): Boolean = when (device) {
        DeviceClass.EYEVUE -> EyevueManager.instanceOrNull()?.isConnected() == true
        DeviceClass.HEY_CYAN -> BleOperateManager.getInstance().isConnected
        else -> false
    }

    suspend fun run(action: GlassesControlAction): LiveControlOutcome {
        val device = DeviceProfileStore.selectedClass(appContext)
        if (!LiveControlToolPolicy.usesGlassesCommands(device)) {
            return LiveControlOutcome.failed("These glasses have no camera or recorder this app can trigger.")
        }
        if (!isConnected(device)) return LiveControlOutcome.failed("The glasses are not connected.")
        return when (device) {
            DeviceClass.EYEVUE -> runEyevue(action)
            DeviceClass.HEY_CYAN -> runHeyCyan(action)
            else -> LiveControlOutcome.failed("These glasses have no camera or recorder this app can trigger.")
        }
    }

    private suspend fun runEyevue(action: GlassesControlAction): LiveControlOutcome {
        val manager = EyevueManager.instanceOrNull()
            ?: return LiveControlOutcome.failed("The glasses are not connected.")
        val state = manager.state.value
        return when (action) {
            GlassesControlAction.TAKE_PHOTO ->
                manager.takeStoredPhotoNow()?.let { LiveControlOutcome.failed(it) }
                    ?: LiveControlOutcome.done("Photo taken and saved on the glasses.")
            GlassesControlAction.START_VIDEO -> when {
                state.isVideoRecording -> LiveControlOutcome.done("A video is already recording on the glasses.")
                else -> manager.setVideoRecordingNow(true)?.let { LiveControlOutcome.failed(it) }
                    ?: LiveControlOutcome.done("Video recording started on the glasses.")
            }
            GlassesControlAction.STOP_VIDEO -> when {
                !state.isVideoRecording -> LiveControlOutcome.done("No video was recording on the glasses.")
                else -> manager.setVideoRecordingNow(false)?.let { LiveControlOutcome.failed(it) }
                    ?: LiveControlOutcome.done("Video recording stopped and saved on the glasses.")
            }
            GlassesControlAction.START_AUDIO -> when {
                state.isAudioRecording -> LiveControlOutcome.done("An audio recording is already running on the glasses.")
                else -> manager.setAudioRecordingNow(true)?.let { LiveControlOutcome.failed(it) }
                    ?: LiveControlOutcome.done("Audio recording started on the glasses.")
            }
            GlassesControlAction.STOP_AUDIO -> when {
                !state.isAudioRecording -> LiveControlOutcome.done("No audio recording was running on the glasses.")
                else -> manager.setAudioRecordingNow(false)?.let { LiveControlOutcome.failed(it) }
                    ?: LiveControlOutcome.done("Audio recording stopped and saved on the glasses.")
            }
        }
    }

    /**
     * HeyCyan's vendor `glassesControl` camera values: `0x01` photo, `0x02`/`0x03` video start/stop,
     * `0x08`/`0x0c` audio recording start/stop (the same bytes the dashboard and auto-capture use).
     */
    private suspend fun runHeyCyan(action: GlassesControlAction): LiveControlOutcome {
        if (action == GlassesControlAction.STOP_VIDEO && !heyCyanVideoRecording()) {
            return LiveControlOutcome.done("No video was recording on the glasses.")
        }
        if (action == GlassesControlAction.START_VIDEO && heyCyanVideoRecording()) {
            return LiveControlOutcome.done("A video is already recording on the glasses.")
        }
        val value = when (action) {
            GlassesControlAction.TAKE_PHOTO -> 0x01
            GlassesControlAction.START_VIDEO -> 0x02
            GlassesControlAction.STOP_VIDEO -> 0x03
            GlassesControlAction.START_AUDIO -> 0x08
            GlassesControlAction.STOP_AUDIO -> 0x0c
        }
        val permit = GlassesSessionCoordinator.tryAcquireBackgroundCommand(DeviceClass.HEY_CYAN)
            ?: return LiveControlOutcome.failed("The glasses are busy with another operation. Try again in a moment.")
        val answered = CompletableDeferred<Boolean>()
        try {
            LargeDataHandler.getInstance().glassesControl(byteArrayOf(0x02, 0x01, value.toByte())) { _, rsp ->
                try {
                    if (rsp.dataType == 1) {
                        val accepted = rsp.errorCode == 0
                        if (accepted) {
                            when (action) {
                                GlassesControlAction.START_VIDEO, GlassesControlAction.STOP_VIDEO ->
                                    setHeyCyanVideoRecording(rsp.workTypeIng == 2)
                                else -> Unit
                            }
                        }
                        answered.complete(accepted)
                    }
                    // Any other dataType is another feature's status frame, not this command's answer.
                } finally {
                    GlassesSessionCoordinator.releaseBackgroundCommand(permit)
                }
            }
        } catch (error: Exception) {
            GlassesSessionCoordinator.releaseBackgroundCommand(permit)
            Log.w(TAG, "HeyCyan ${action.name} failed: ${error.message}")
            return LiveControlOutcome.failed("The glasses did not accept the command.")
        }
        val accepted = withTimeoutOrNull(HEY_CYAN_RESPONSE_TIMEOUT_MS) { answered.await() }
        GlassesSessionCoordinator.releaseBackgroundCommand(permit)
        if (accepted == false) return LiveControlOutcome.failed("The glasses refused the command.")
        val confirmed = accepted == true
        return LiveControlOutcome.done(
            when (action) {
                GlassesControlAction.TAKE_PHOTO ->
                    if (confirmed) "Photo taken and saved on the glasses." else "The glasses were asked for a photo; they did not confirm it."
                GlassesControlAction.START_VIDEO -> "Video recording started on the glasses."
                GlassesControlAction.STOP_VIDEO -> "Video recording stopped and saved on the glasses."
                GlassesControlAction.START_AUDIO -> "Audio recording started on the glasses."
                GlassesControlAction.STOP_AUDIO -> "Audio recording stopped and saved on the glasses."
            },
        )
    }

    private fun heyCyanVideoRecording(): Boolean = MediaPrefs.GlassesMedia.videoRecording[appContext]

    /** Mirrors [com.fersaiyan.cyanbridge.glasses.HeyCyanRecordingControls]: video pauses auto-capture. */
    private fun setHeyCyanVideoRecording(recording: Boolean) {
        MediaPrefs.GlassesMedia.videoRecording[appContext] = recording
        AutoAudioCapturePrefs.setPausedForVideo(appContext, recording)
    }

    private companion object {
        const val TAG = "LiveGlassesControls"

        /** A vendor acknowledgement arrives in well under a second on a live link. */
        const val HEY_CYAN_RESPONSE_TIMEOUT_MS = 2_500L
    }
}
