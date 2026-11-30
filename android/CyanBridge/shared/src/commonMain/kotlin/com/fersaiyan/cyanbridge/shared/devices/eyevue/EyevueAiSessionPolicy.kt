package com.fersaiyan.cyanbridge.shared.devices.eyevue

/**
 * When the app may write `0x56` (stop voice recognition) to the glasses.
 *
 * Two findings from the CY 03 field logs drive this. The write is the one that cuts an AI photo
 * stream at ~5 KB, so it must never go out while a capture owns the camera. And one wake already
 * closes the glasses' own AI session, so the second copy the app sends 31 ms later (09:32:41 log,
 * once from the wake route and once from the voice query that follows) only adds traffic to a slow
 * link; a real later wake is far outside the window.
 */
object EyevueAiSessionPolicy {
    /** One wake already closed the session; a copy inside this window adds nothing. */
    const val STOP_VOICE_DUPLICATE_WINDOW_MS = 1_200L

    /**
     * True when `0x56` should be written now. [lastStopVoiceAtMs] is the monotonic time of the last
     * write that went out (null when none has), [capturingPhoto] is the AI-photo capture lock.
     */
    fun shouldWriteStopVoice(
        nowMs: Long,
        lastStopVoiceAtMs: Long?,
        capturingPhoto: Boolean,
    ): Boolean {
        // A capture that streams owns the AI session: this write is what killed the transfer.
        if (capturingPhoto) return false
        val last = lastStopVoiceAtMs ?: return true
        return nowMs - last >= STOP_VOICE_DUPLICATE_WINDOW_MS
    }
}
