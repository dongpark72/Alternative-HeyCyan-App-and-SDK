package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.media.AudioManager
import android.util.Log
import android.view.KeyEvent

/**
 * Media volume and transport keys for the Live tools. Both act on the phone's active audio route,
 * which is the paired glasses or Bluetooth handsfree when the phone plays through them, so the user
 * hears the change on the glasses without a vendor BLE command.
 *
 * [AudioManager.dispatchMediaKeyEvent] delivers a simulated media button to the platform's current
 * media key consumer (the music or podcast app behind the active media session); it is not a vendor
 * command and needs no extra permission.
 */
internal class LivePhoneAudio(context: Context) {
    private val appContext = context.applicationContext

    fun run(toolName: String): LiveControlOutcome = when (toolName) {
        GeminiLiveTools.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
        GeminiLiveTools.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
        GeminiLiveTools.MEDIA_NEXT -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Next track requested.")
        GeminiLiveTools.MEDIA_PREVIOUS -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous track requested.")
        GeminiLiveTools.MEDIA_PLAY_PAUSE -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Play or pause sent.")
        else -> LiveControlOutcome.failed("Unknown audio control.")
    }

    private fun adjustVolume(direction: Int): LiveControlOutcome = runCatching {
        val audio = audioManager()
        // No UI flag: the screen may be off, and the glasses show the change themselves.
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        val level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        LiveControlOutcome.done("Media volume is now $level of $max.")
    }.getOrElse { error ->
        Log.w(TAG, "Media volume change failed: ${error.message}")
        LiveControlOutcome.failed("The media volume did not change.")
    }

    private fun sendMediaKey(keyCode: Int, message: String): LiveControlOutcome = runCatching {
        val audio = audioManager()
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        LiveControlOutcome.done(message)
    }.getOrElse { error ->
        Log.w(TAG, "Media key $keyCode failed: ${error.message}")
        LiveControlOutcome.failed("The media key could not be sent.")
    }

    private fun audioManager(): AudioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private companion object {
        const val TAG = "LivePhoneAudio"
    }
}
