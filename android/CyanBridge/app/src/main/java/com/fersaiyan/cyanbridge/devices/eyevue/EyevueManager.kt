package com.fersaiyan.cyanbridge.devices.eyevue

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoCapture
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoTransferException
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.NativeGlassesPhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueAiSessionPolicy
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrame
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspOtaSender
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspTargetInfo
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveImageButtonRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

data class EyevueState(
    val connectionLabel: String = "Disconnected",
    val protocolState: String = EyevueGattState.DISCONNECTED.name,
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val storageCount: Int? = null,
    val wifiSsid: String? = null,
    val customer: String? = null,
    val project: String? = null,
    val isVideoRecording: Boolean = false,
    val isAudioRecording: Boolean = false,
    val aiWakeWordEnabled: Boolean? = null,
    val localOfflineSpeechEnabled: Boolean? = null,
    val lastError: String? = null,
)

/** Progress of an EyeVue RCSP firmware install. */
sealed interface RcspInstallProgress {
    /** [cancelable]: stopping now keeps the installed firmware (a dual-bank transfer). */
    data class Sending(val percent: Int, val cancelable: Boolean) : RcspInstallProgress

    /** The glasses dropped the link to restart as part of the update; reconnecting. */
    data object Restarting : RcspInstallProgress
}

/** Owns Eyevue's native BLE connection and exposes vendor commands to the app. */
class EyevueManager private constructor(context: Context) {
    companion object {
        private const val TAG = "EyevueManager"
        private const val RCSP_IDLE_TIMEOUT_MS = 20_000L
        private const val RCSP_INFO_TIMEOUT_MS = 6_000L
        private const val RCSP_RESTART_WAIT_MS = 4_000L
        private const val RCSP_RECONNECT_ATTEMPTS = 20
        private const val RCSP_RECONNECT_DELAY_MS = 3_000L
        private const val RCSP_CANCEL_POLL_MS = 500L
        /**
         * Gap between the startup commands. The vendor `Star Glasses` app leaves 150-200 ms between
         * every `AB-55` write and waits for its WriteReq acknowledgement; a `CY 03` (TK80171/JL7018)
         * unit drops commands that arrive back-to-back, which left its battery/storage at `--`.
         */
        private const val STARTUP_COMMAND_GAP_MS = 200L
        /** AI-photo tries per request (the glasses sometimes cut a slow transfer). */
        private const val AI_PHOTO_ATTEMPTS = 2
        private const val AI_PHOTO_RETRY_DELAY_MS = 400L
        /** How many recent AA14 command ids to keep for field diagnostics. */
        private const val DIAGNOSTIC_FRAME_HISTORY = 12
        /** Command ids this app already handles, so a field log flags only the unknown ones. */
        private val KNOWN_COMMAND_IDS = setOf(
            EyevueProtocol.CMD_BRIGHTNESS,
            EyevueProtocol.CMD_RECORD_TIME,
            EyevueProtocol.CMD_WEAR_DETECT,
            EyevueProtocol.CMD_GET_CAPACITY,
            EyevueProtocol.CMD_GET_BATTERY,
            EyevueProtocol.CMD_TAKE_PHOTO,
            EyevueProtocol.CMD_RECORD_VIDEO,
            EyevueProtocol.CMD_STOP_RECORD,
            EyevueProtocol.CMD_CONTROL_MUSIC,
            EyevueProtocol.CMD_CONTROL_VOLUME,
            EyevueProtocol.CMD_RECORD_AUDIO,
            EyevueProtocol.CMD_GET_WIFI_INFO,
            EyevueProtocol.CMD_GET_CUSTOMER,
            EyevueProtocol.CMD_APP_LIVE,
            EyevueProtocol.CMD_GET_DEVICE_STATUS,
            EyevueProtocol.CMD_GET_DEVICE_INFO,
            EyevueProtocol.CMD_GET_VOLUME,
            EyevueProtocol.CMD_GET_MEDIA_COUNT,
            EyevueProtocol.CMD_SET_TIME,
            EyevueProtocol.CMD_FILE_DOWNLOAD_FINISH,
            EyevueProtocol.CMD_GET_SUPPORT_FUNCTION,
            EyevueProtocol.CMD_STOP_VOICE_RECOGNITION,
            EyevueProtocol.CMD_START_VOICE_STREAM,
            EyevueProtocol.CMD_GET_VOICE_ASSISTANT_STATUS,
            EyevueProtocol.CMD_SET_VOICE_ASSISTANT_STATUS,
            EyevueProtocol.CMD_RECEIVE_BATTERY,
            EyevueProtocol.CMD_RECEIVE_WIFI_INFO,
            EyevueProtocol.CMD_RECEIVE_THUMBNAIL_COUNT,
            EyevueProtocol.CMD_RECEIVE_CUSTOMER,
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA,
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA_START,
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA_END,
            EyevueProtocol.CMD_RECEIVE_VOICE_ASSISTANT_STATE,
            EyevueProtocol.CMD_RECEIVE_PHOTO_DATA,
        )

        @Volatile
        private var instance: EyevueManager? = null

        fun getInstance(context: Context): EyevueManager =
            instance ?: synchronized(this) {
                instance ?: EyevueManager(context.applicationContext).also { instance = it }
            }

        /** The manager if EyeVue was used in this process (so switching devices does not create one). */
        fun instanceOrNull(): EyevueManager? = instance
    }

    private val client = EyevueGattClient(context.applicationContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(EyevueState())
    private val _wakeWordEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var connectJob: Job? = null

    /** Field diagnostics: recent AA14 command ids plus the AA15 photo-stream bookkeeping. */
    private val diagnosticsLock = Any()
    private val recentFrameIds = ArrayDeque<String>()
    private val unknownFrameIds = mutableSetOf<Int>()
    private var aa15PacketCount = 0
    private var aa15LastSummary = "none"
    private var photoShutterSummary = "not requested"
    /** Arrival time of the previous AA15 packet, so a log shows the chunk rate the link allows. */
    @Volatile
    private var lastPhotoPacketAt = 0L

    private val photoCapture = NativeGlassesPhotoCapture(
        device = DeviceClass.EYEVUE,
        connected = client::isConnected,
        trigger = {
            // AA15 AI stream; await the actual write rather than launching a detached command.
            val sent = sendNow(EyevueProtocol.buildAiPhotoPacket(), "take AI photo")
            synchronized(diagnosticsLock) {
                photoShutterSummary = if (sent) "AI shutter written" else "AI shutter write failed"
            }
            if (!sent) {
                throw IOException("Could not request the Eyevue photo")
            }
        },
        resetStream = client::resetPhotoStream,
        manualScope = scope,
    )

    val state: StateFlow<EyevueState> = _state.asStateFlow()
    val wakeWordEvents: SharedFlow<Unit> = _wakeWordEvents.asSharedFlow()
    private val rcspMutex = Mutex()

    /** Rising edge of the glasses' own AI session (0x45), so one wake raises one event. */
    @Volatile
    private var glassesAiSessionActive = false

    /** Serialises the 0x56 decision with its write, so two callers in one moment cannot both send. */
    private val stopVoiceMutex = Mutex()

    /** Monotonic time of the last `0x56` that went out; 0 when this link never sent one. */
    @Volatile
    private var lastStopVoiceAtMs = 0L

    /** The RCSP target info read last on this connection (firmware version). */
    @Volatile var rcspInfo: RcspTargetInfo? = null
        private set

    init {
        client.photoPacketListener = { packet ->
            val commandId = if (packet.size > 4) packet[4].toInt() and 255 else -1
            synchronized(diagnosticsLock) {
                aa15PacketCount++
                aa15LastSummary = "cmd=0x%02X len=%d".format(commandId, packet.size)
            }
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val sinceLastMs = if (lastPhotoPacketAt == 0L) 0L else nowMs - lastPhotoPacketAt
            lastPhotoPacketAt = nowMs
            when (commandId) {
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START -> Log.d(
                    TAG,
                    "Eyevue AA15 stream start len=%d declared=%d hex=%s".format(
                        packet.size,
                        client.photoStreamDeclaredBytes(),
                        hexOf(packet, maxBytes = packet.size),
                    ),
                )
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA -> {
                    // One compact line per chunk: the full hex of every 508-byte packet used to make
                    // the log unreadable and slowed the BLE callback thread during a transfer.
                    val offset = if (packet.size >= 9) {
                        ((packet[5].toInt() and 0xFF) shl 24) or ((packet[6].toInt() and 0xFF) shl 16) or
                            ((packet[7].toInt() and 0xFF) shl 8) or (packet[8].toInt() and 0xFF)
                    } else {
                        -1
                    }
                    // dt is how fast the link delivers chunks: ~15-30 ms with the vendor app's
                    // high-priority connection, ~350 ms when the link idles.
                    Log.d(
                        TAG,
                        "Eyevue AA15 chunk len=%d offset=%d assembled=%d dt=%dms".format(
                            packet.size,
                            offset,
                            client.photoStreamAssembledBytes(),
                            sinceLastMs,
                        ),
                    )
                }
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END -> Log.i(
                    TAG,
                    "Eyevue AA15 photo stream end len=%d assembled=%d".format(
                        packet.size,
                        client.photoStreamAssembledBytes(),
                    ),
                )
                else -> Log.d(TAG, "Eyevue AA15 packet cmd=0x%02X len=%d hex=%s".format(commandId, packet.size, hexOf(packet)))
            }
            photoCapture.onPacket()
            if (commandId == EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START) {
                GeminiLiveImageButtonRouter.nativePhotoReceiver(DeviceClass.EYEVUE)?.let { receiver ->
                    photoCapture.onManualStreamStart(12_000, receiver)
                }
            }
        }
        client.photoListener = { image -> photoCapture.onPhoto(image) }
        scope.launch {
            client.state.collect { gattState ->
                if (gattState == EyevueGattState.DISCONNECTED || gattState == EyevueGattState.ERROR) {
                    GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
                    // The link loss invalidates any one-shot Eyevue permit too; otherwise a command
                    // whose vendor callback never arrived kept the slot and blocked AI photos.
                    GlassesSessionCoordinator.clearBackgroundCommands(DeviceClass.EYEVUE)
                    glassesAiSessionActive = false
                    // A new link has its own AI session, so its first 0x56 must not be taken for a
                    // duplicate of one the previous link already received.
                    lastStopVoiceAtMs = 0L
                }
                val current = _state.value
                val label = when (gattState) {
                    EyevueGattState.DISCONNECTED -> "Eyevue disconnected"
                    EyevueGattState.CONNECTING -> "Connecting to Eyevue"
                    EyevueGattState.CONNECTED -> "Eyevue connected"
                    EyevueGattState.ERROR -> current.lastError ?: "Eyevue connection failed"
                }
                _state.value = current.copy(
                    connectionLabel = label,
                    protocolState = gattState.name,
                )
            }
        }
        scope.launch {
            client.frames.collect(::handleFrame)
        }
    }

    fun connect(address: String, deviceName: String? = null, force: Boolean = false) {
        val normalized = address.trim()
        if (normalized.isBlank()) {
            updateError("No Eyevue Bluetooth address was selected")
            return
        }
        val previous = _state.value
        // A live link to the same unit is kept: the auto-pair loop calls connect() each time it
        // sees the glasses, and rebuilding the state here wiped the battery/storage the dashboard
        // was showing and re-sent the whole startup burst. The user's own "Reconnect" button
        // passes force = true to rebuild a link it considers stuck.
        if (!force && client.isConnected() && normalized.equals(previous.deviceAddress, ignoreCase = true)) {
            if (deviceName != null && deviceName != previous.deviceName) {
                _state.value = previous.copy(deviceName = deviceName)
            }
            send(EyevueProtocol.buildGetBatteryPacket(), "get battery")
            return
        }
        connectJob?.cancel()
        GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
        // The GATT client keeps an open link as is: drop it first when other glasses were chosen.
        val sameUnit = previous.deviceAddress != null &&
            previous.deviceAddress.equals(normalized, ignoreCase = true)
        if (previous.deviceAddress != null && !sameUnit) client.disconnect()
        _state.value = EyevueState(
            connectionLabel = "Connecting to Eyevue",
            protocolState = EyevueGattState.CONNECTING.name,
            deviceAddress = normalized,
            deviceName = deviceName,
            // A reconnect of the same unit keeps the last readings until the burst refreshes them,
            // so the dashboard does not fall back to `--` for the seconds a link takes to settle.
            batteryPercent = if (sameUnit) previous.batteryPercent else null,
            storageCount = if (sameUnit) previous.storageCount else null,
        )
        connectJob = scope.launch {
            val result = client.connect(normalized)
            if (result.isFailure) {
                updateError(result.exceptionOrNull()?.message ?: "Eyevue connection failed")
                return@launch
            }

            _state.value = _state.value.copy(
                connectionLabel = "Eyevue connected",
                protocolState = EyevueGattState.CONNECTED.name,
                lastError = null,
            )
            // Match the vendor startup burst without sending any Oudmon command. The gap mirrors
            // the vendor app (150-200 ms after each WriteReq acknowledgement) because CY 03 drops
            // writes that follow each other immediately.
            sendNow(EyevueProtocol.buildGetCustomerPacket(), "get customer")
            delay(STARTUP_COMMAND_GAP_MS)
            sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")
            delay(STARTUP_COMMAND_GAP_MS)
            sendNow(EyevueProtocol.buildGetCapacityPacket(), "get capacity")
            delay(STARTUP_COMMAND_GAP_MS)
            // CY 03 answers CMD_GET_MEDIA_COUNT (64) with CMD_RECEIVE_THUMBNAIL_COUNT (66), which is
            // what fills the storage counter on the dashboard.
            sendNow(EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_MEDIA_COUNT, 0), "get media count")
            delay(STARTUP_COMMAND_GAP_MS)
            sendNow(EyevueProtocol.buildGetVoiceAssistantStatusPacket(), "get AI wake-word status")
        }
    }

    fun disconnect() {
        GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
        GlassesSessionCoordinator.clearBackgroundCommands(DeviceClass.EYEVUE)
        connectJob?.cancel()
        connectJob = null
        client.disconnect()
        _state.value = EyevueState(
            connectionLabel = "Eyevue disconnected",
            protocolState = EyevueGattState.DISCONNECTED.name,
        )
    }

    fun isConnected(): Boolean = client.isConnected()

    /**
     * Homescreen/manual shutter. Sends `AB 55 00 03 22 30 52`.
     * Saves to glasses storage and flashes the LED.
     */
    fun takeManualPhoto() = send(
        EyevueProtocol.buildManualPhotoPacket(),
        "take photo",
    )

    fun takePhoto(highQuality: Boolean = false) = send(
        EyevueProtocol.buildPhotoPacket(highQuality),
        "take photo",
    )

    suspend fun capturePhotoForAi(timeoutMs: Long = 12_000L): ByteArray {
        try {
            var lastError: GlassesPhotoTransferException? = null
            // Two tries: a CY 03 drops the AI stream when the link is slow (the AI session closes
            // before the last chunks), and a second shutter on the now-idle link often gets through.
            repeat(AI_PHOTO_ATTEMPTS) { attempt ->
                resetPhotoDiagnostics()
                // Re-assert the vendor's fast connection every time: Android returns the link to balanced
                // parameters when the app idles, which is what made the chunks arrive 350 ms apart.
                client.requestHighPriority()
                try {
                    // The retry gets a shorter deadline: the user is waiting on a photo, and a second
                    // attempt on the same link rarely needs the full window.
                    return photoCapture.capture(if (attempt == 0) timeoutMs else minOf(timeoutMs, 8_000L))
                } catch (error: GlassesPhotoTransferException) {
                    lastError = error
                    // The UI shows one generic sentence; keep what actually arrived on the link in the log
                    // and in the exception so a field test says which packet was missing.
                    val detail = photoDiagnostics()
                    Log.w(TAG, "Eyevue AI photo attempt ${attempt + 1} failed: ${error.message} | ${detail}")
                    if (attempt == AI_PHOTO_ATTEMPTS - 1 || !client.isConnected()) {
                        throw GlassesPhotoTransferException("${error.message} [$detail]", error)
                    }
                    delay(AI_PHOTO_RETRY_DELAY_MS)
                }
            }
            throw lastError ?: GlassesPhotoTransferException("EYEVUE photo capture failed")
        } finally {
            // Runs after the transport released the capture lock (its stream drain is inside
            // withCapture), so this cannot cut a transfer — and on a failure too, so a dead attempt
            // never leaves the glasses sitting in the AI session the shutter opened.
            withContext(NonCancellable) { closeAiSessionAfterPhoto() }
        }
    }

    /**
     * The glasses keep the AI session their shutter opened (`0x45` `01 00 …`) until the app closes
     * it. After the 09:38 AI photo the CY 03 stayed in that session and stopped reporting
     * "Hey Star" until the app was restarted; the vendor app writes `0x56` once when the photo is
     * done, so the same close runs at the end of every AI photo here.
     */
    private suspend fun closeAiSessionAfterPhoto() {
        if (stopVoiceRecognitionNow("close the glasses AI session after the AI photo")) {
            Log.i(TAG, "Eyevue AI photo finished — closed the glasses AI session (0x56)")
        }
    }

    fun stopVoiceRecognition() {
        scope.launch { stopVoiceRecognitionNow("stop voice recognition") }
    }

    /**
     * The single `0x56` write path. Refused while an AI photo streams (that write cut the transfer
     * at ~5 KB) and within the duplicate window of the previous one (the 09:32:41 log shows two
     * writes 31 ms apart for one wake). Returns true when the frame actually went out.
     */
    private suspend fun stopVoiceRecognitionNow(operation: String): Boolean = stopVoiceMutex.withLock {
        val now = android.os.SystemClock.elapsedRealtime()
        val capturing = GlassesPhotoCapture.isCapturing(DeviceClass.EYEVUE)
        val last = lastStopVoiceAtMs.takeIf { it > 0L }
        if (!EyevueAiSessionPolicy.shouldWriteStopVoice(now, last, capturing)) {
            val why = if (capturing) {
                "an AI photo capture owns the link"
            } else {
                "already sent ${now - (last ?: now)} ms ago"
            }
            Log.i(TAG, "Eyevue 0x56 skipped ($operation): $why")
            return@withLock false
        }
        val sent = sendNow(EyevueProtocol.buildStopVoiceRecognitionPacket(), operation)
        if (sent) {
            lastStopVoiceAtMs = android.os.SystemClock.elapsedRealtime()
            // The write closed the glasses' session; the glasses may not confirm it with an idle
            // 0x45 frame, and a stale true would swallow the next wake's rising edge.
            glassesAiSessionActive = false
        }
        sent
    }

    fun toggleVideo() {
        launchCameraCommand("toggle video") {
            val start = !_state.value.isVideoRecording
            if (sendNow(if (start) EyevueProtocol.buildStartVideoPacket() else EyevueProtocol.buildStopVideoPacket(), "toggle video")) {
                _state.value = _state.value.copy(isVideoRecording = start)
            }
        }
    }

    fun toggleAudio() {
        launchCameraCommand("toggle audio") {
            val start = !_state.value.isAudioRecording
            if (sendNow(EyevueProtocol.buildAudioPacket(start), "toggle audio")) {
                _state.value = _state.value.copy(isAudioRecording = start)
            }
        }
    }

    /**
     * Live tool shutter: the manual shutter (`0x22 0x30`, [EyevueProtocol.buildManualPhotoPacket])
     * that saves the photo on the glasses and flashes the LED — byte-identical to the homescreen
     * camera button. The AI shutter (`0x22 0x31`) is deliberately not used: it streams the image to
     * the phone instead of keeping it on the glasses.
     *
     * Null when the frame went out; otherwise the reason it did not (the link is busy with another
     * capture, or the write failed).
     */
    suspend fun takeStoredPhotoNow(): String? =
        cameraCommandNow(EyevueProtocol.buildManualPhotoPacket(), "take photo")

    /** Live tool video control ([EyevueProtocol.buildStartVideoPacket] / [buildStopVideoPacket]). */
    suspend fun setVideoRecordingNow(start: Boolean): String? {
        val reason = cameraCommandNow(
            if (start) EyevueProtocol.buildStartVideoPacket() else EyevueProtocol.buildStopVideoPacket(),
            if (start) "start video" else "stop video",
        )
        if (reason == null) _state.value = _state.value.copy(isVideoRecording = start)
        return reason
    }

    /** Live tool audio-only recording ([EyevueProtocol.buildAudioPacket]). */
    suspend fun setAudioRecordingNow(start: Boolean): String? {
        val reason = cameraCommandNow(
            EyevueProtocol.buildAudioPacket(start),
            if (start) "start audio recording" else "stop audio recording",
        )
        if (reason == null) _state.value = _state.value.copy(isAudioRecording = start)
        return reason
    }

    /**
     * One camera/recorder command under the shared capture lease, answered only after the write
     * returned: a Live tool call must not claim a photo the glasses never received.
     */
    private suspend fun cameraCommandNow(packet: ByteArray, operation: String): String? =
        try {
            GlassesPhotoCapture.withCapture(DeviceClass.EYEVUE) {
                if (sendNow(packet, operation)) null else "write failed"
            }
        } catch (error: Exception) {
            // A busy capture is not a link error: only log it, so the dashboard keeps its status.
            Log.w(TAG, "Eyevue $operation refused: ${error.message}")
            error.message ?: "the glasses refused the command"
        }

    fun requestBattery() = send(EyevueProtocol.buildGetBatteryPacket(), "get battery")

    fun requestMediaCount() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_MEDIA_COUNT, 0),
        "get media count",
    )

    fun requestDeviceInfo() = send(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info")

    fun requestSupportFunction() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_SUPPORT_FUNCTION, 0),
        "get supported functions",
    )

    fun requestWifiInfo(p2p: Boolean) = send(
        EyevueProtocol.buildGetWifiInfoPacket(p2p),
        "get Wi-Fi information",
    )

    /** Requests the thumbnail count and waits for the 64/66 reply. Null on timeout. */
    suspend fun awaitMediaCount(timeoutMs: Long = 8_000L): Int? {
        _state.value = _state.value.copy(storageCount = null)
        if (!sendNow(EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_MEDIA_COUNT, 0), "get media count")) {
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { it.storageCount != null }
                .first()
                .storageCount
        }
    }

    /** Requests the battery level and waits for the reply. Null on timeout. */
    suspend fun awaitBatteryPercent(timeoutMs: Long = 8_000L): Int? {
        _state.value = _state.value.copy(batteryPercent = null)
        if (!sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")) {
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { it.batteryPercent != null }
                .first()
                .batteryPercent
        }
    }

    suspend fun awaitWifiSsid(p2p: Boolean, timeoutMs: Long = 15_000L): String? {
        _state.value = _state.value.copy(wifiSsid = null)
        if (!sendNow(EyevueProtocol.buildGetWifiInfoPacket(p2p), "start media Wi-Fi")) {
            throw IOException("Could not request the Eyevue media Wi-Fi network")
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { !it.wifiSsid.isNullOrBlank() }
                .first()
                .wifiSsid
        }
    }

    suspend fun awaitProject(timeoutMs: Long = 15_000L): String? = coroutineScope {
        _state.value = _state.value.copy(customer = null, project = null)
        val project = async(start = CoroutineStart.UNDISPATCHED) {
            state
                .filter { !it.project.isNullOrBlank() }
                .first()
                .project
        }
        try {
            if (!sendNow(EyevueProtocol.buildGetCustomerPacket(), "get customer")) {
                throw IOException("Could not request the Eyevue project/model")
            }
            withTimeoutOrNull(timeoutMs) { project.await() }
        } finally {
            if (project.isActive) project.cancel()
        }
    }

    suspend fun startLiveAndAwaitSsid(ap: Boolean, timeoutMs: Long = 15_000L): String? = coroutineScope {
        _state.value = _state.value.copy(wifiSsid = null)
        val ssid = async(start = CoroutineStart.UNDISPATCHED) {
            state
                .filter { !it.wifiSsid.isNullOrBlank() }
                .first()
                .wifiSsid
        }
        val packet = if (ap) {
            EyevueProtocol.buildStartLiveApPacket()
        } else {
            EyevueProtocol.buildStartLiveP2pPacket()
        }
        try {
            if (!sendNow(packet, "start live")) {
                throw IOException("Could not send the Eyevue live command")
            }
            withTimeoutOrNull(timeoutMs) { ssid.await() }
        } finally {
            if (ssid.isActive) ssid.cancel()
        }
    }

    suspend fun stopLiveBlocking() {
        sendNow(EyevueProtocol.buildFinishTransferPacket(), "stop live")
    }

    fun syncTime() = send(EyevueProtocol.buildSetTimePacket(), "sync time")

    fun requestVolume() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_VOLUME, 0),
        "get volume",
    )

    fun setWearingDetection(enabled: Boolean) = send(
        EyevueProtocol.buildWearDetectionPacket(enabled),
        "set wearing detection",
    )

    fun setRecordingDuration(seconds: Int) = send(
        EyevueProtocol.buildRecordDurationPacket(seconds),
        "set recording duration",
    )

    fun finishTransfer() = send(EyevueProtocol.buildFinishTransferPacket(), "finish transfer")

    /**
     * Vendor stopP2pWifiConnect mirror: clear the glasses storage only when every
     * file arrived, report partial progress otherwise, keep files when nothing did.
     * Suspending so cleanup ordering stays explicit.
     */
    suspend fun finishMediaSync(completed: Int, total: Int) {
        val packet = when {
            completed > 0 && completed == total -> EyevueProtocol.buildFinishTransferAndClearPacket()
            completed > 0 -> EyevueProtocol.buildFinishTransferPartialPacket(completed)
            else -> EyevueProtocol.buildFinishTransferPacket()
        }
        sendNow(packet, "finish transfer")
    }

    // ── Glasses microphone (customization wake samples) ──

    /** Opens the glasses-mic Opus stream; [listener] gets every 0x46 payload (N x 40-byte packets). */
    suspend fun startMicStream(listener: (ByteArray) -> Unit): Boolean {
        client.voiceListener = listener
        val sent = sendNow(EyevueProtocol.buildStartVoiceStreamPacket(), "start the glasses microphone")
        if (!sent) client.voiceListener = null
        return sent
    }

    suspend fun stopMicStream() {
        try {
            sendNow(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop the glasses microphone")
        } finally {
            client.voiceListener = null
        }
    }

    // ── JieLi RCSP (AE00): firmware version and firmware update ──

    /** Authenticates on AE00 and reads the target info (op 0x03); null when the glasses do not answer. */
    suspend fun readRcspTargetInfo(): RcspTargetInfo? = rcspMutex.withLock {
        if (!client.isConnected() || !client.hasRcsp()) return@withLock null
        val sender = RcspOtaSender(ByteArray(0), readInfoOnly = true)
        val result = runRcsp(sender, reconnect = { false }, onProgress = {}, cancelRequested = { false }, idleTimeoutMs = RCSP_INFO_TIMEOUT_MS)
        if (result == "ok") sender.info.also { rcspInfo = it } else {
            Log.w(TAG, "RCSP target info failed: $result")
            null
        }
    }

    /**
     * Installs a `.ufw` through JieLi RCSP. The glasses restart during the update; this reconnects
     * by address (the loader exposes only AE00). Returns "ok" or "error: ...".
     */
    suspend fun installRcspFirmware(ufw: ByteArray, onProgress: (String) -> Unit): String =
        installRcspFirmware(ufw, cancelRequested = { false }) { event ->
            onProgress(
                when (event) {
                    is RcspInstallProgress.Sending -> "Sending firmware: ${event.percent}%"
                    RcspInstallProgress.Restarting -> "The glasses are restarting; reconnecting…"
                },
            )
        }

    /**
     * [installRcspFirmware] with structured progress and a cancel request: [cancelRequested] is
     * honoured only while stopping keeps the installed firmware intact ([RcspOtaSender.canCancel]);
     * a cancelled install returns "error: cancelled".
     */
    suspend fun installRcspFirmware(
        ufw: ByteArray,
        cancelRequested: () -> Boolean,
        onEvent: (RcspInstallProgress) -> Unit,
    ): String = rcspMutex.withLock {
        val address = _state.value.deviceAddress ?: return@withLock "error: no EyeVue address"
        if (!client.isConnected()) return@withLock "error: EyeVue is not connected"
        val sender = RcspOtaSender(ufw)
        val result = runRcsp(
            sender,
            reconnect = {
                onEvent(RcspInstallProgress.Restarting)
                reconnectForUpdate(address)
            },
            onProgress = onEvent,
            cancelRequested = cancelRequested,
        )
        rcspInfo = sender.info
        if (result == "ok") {
            "ok: firmware ${sender.versionBefore ?: "?"} -> ${sender.info.version ?: "?"}"
        } else {
            result
        }
    }

    private suspend fun reconnectForUpdate(address: String): Boolean {
        repeat(RCSP_RECONNECT_ATTEMPTS) {
            delay(RCSP_RECONNECT_DELAY_MS)
            client.disconnect()
            if (client.connect(address, requireVendorService = false).isSuccess) return true
        }
        return false
    }

    private suspend fun runRcsp(
        sender: RcspOtaSender,
        reconnect: suspend () -> Boolean,
        onProgress: (RcspInstallProgress) -> Unit,
        cancelRequested: () -> Boolean,
        idleTimeoutMs: Long = RCSP_IDLE_TIMEOUT_MS,
    ): String {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        client.rcspListener = { incoming.trySend(it) }
        try {
            if (client.enableRcsp().isFailure) return "error: the glasses have no JieLi update service"
            suspend fun flush(): Boolean {
                // Remember a passed auth before writing: the next session on this link reuses it.
                if (sender.linkAuthenticated) client.markRcspAuthenticated()
                return sender.drainOutbox().all { client.writeRcsp(it).isSuccess }
            }
            sender.onConnected(linkAuthenticated = client.rcspAuthenticated)
            if (!flush()) return "error: write failed"
            var lastPercent = -1
            while (sender.state != RcspOtaSender.State.DONE) {
                if (cancelRequested() && sender.cancel()) {
                    flush()
                    return "error: cancelled"
                }
                val restarting = sender.state == RcspOtaSender.State.RECONNECT || sender.state == RcspOtaSender.State.REBOOTING
                // Short waits so a cancel request is seen promptly; the idle limit stays the same.
                val wait = if (restarting) RCSP_RESTART_WAIT_MS else idleTimeoutMs
                var data: ByteArray? = null
                var waited = 0L
                while (data == null && waited < wait && !(cancelRequested() && sender.canCancel)) {
                    val slice = minOf(RCSP_CANCEL_POLL_MS, wait - waited)
                    data = withTimeoutOrNull(slice) { incoming.receive() }
                    waited += slice
                }
                if (data == null && cancelRequested() && sender.canCancel) continue
                if (data != null) {
                    sender.onBytes(data)
                    if (!flush() && !restarting) return "error: write failed"
                    sender.progressPercent?.takeIf { it != lastPercent }?.let {
                        lastPercent = it
                        onProgress(RcspInstallProgress.Sending(it, cancelable = sender.canCancel))
                    }
                    continue
                }
                if (!restarting && client.isConnected()) return "error: the glasses stopped answering (${sender.state})"
                val wasRebooting = sender.state == RcspOtaSender.State.REBOOTING
                if (!reconnect()) {
                    return if (wasRebooting) "ok" else "error: could not reconnect to the glasses"
                }
                if (client.enableRcsp().isFailure) return "error: the glasses have no JieLi update service after restart"
                while (incoming.tryReceive().isSuccess) Unit
                sender.onReconnected()
                if (!flush()) return "error: write failed"
            }
            return sender.result ?: "error: no result"
        } finally {
            client.rcspListener = null
        }
    }

    private fun send(packet: ByteArray, operation: String) {
        if (packet.size > 4 && (packet[4].toInt() and 255) == EyevueProtocol.CMD_TAKE_PHOTO) {
            launchCameraCommand(operation) { sendNow(packet, operation) }
            return
        }
        scope.launch { sendNow(packet, operation) }
    }

    private fun launchCameraCommand(operation: String, block: suspend () -> Unit) {
        scope.launch {
            runCatching { GlassesPhotoCapture.withCapture(DeviceClass.EYEVUE) { block() } }
                .onFailure { updateError("Could not $operation: ${it.message}") }
        }
    }

    private suspend fun sendNow(packet: ByteArray, operation: String): Boolean {
        val result = client.write(packet)
        if (result.isFailure) {
            val error = result.exceptionOrNull() ?: IOException("Unknown Eyevue write failure")
            Log.w(TAG, "Eyevue $operation failed: ${error.message}")
            updateError("Could not $operation: ${error.message}")
            return false
        } else {
            Log.d(TAG, "Eyevue command sent: $operation")
            return true
        }
    }

    private fun handleFrame(frame: EyevueFrame) {
        Log.d(TAG, "Eyevue frame cmd=${frame.commandId} payloadSize=${frame.payload.size}")
        recordFrameForDiagnostics(frame)
        if (frame.commandId !in KNOWN_COMMAND_IDS) {
            val firstSighting = synchronized(diagnosticsLock) { unknownFrameIds.add(frame.commandId) }
            if (firstSighting) {
                Log.i(
                    TAG,
                    "Eyevue unknown command 0x%02X (%d bytes) hex=%s".format(
                        frame.commandId, frame.payload.size, hexOf(frame.payload),
                    ),
                )
            }
        }
        EyevueProtocol.parseBattery(frame)?.let { battery ->
            _state.value = _state.value.copy(
                batteryPercent = battery.percent.coerceIn(0, 100),
                isCharging = battery.isCharging,
                lastError = null,
            )
        }
        EyevueProtocol.parseWifiSsid(frame)?.let { ssid ->
            _state.value = _state.value.copy(wifiSsid = ssid, lastError = null)
        }
        EyevueProtocol.parseCustomer(frame)?.let { customer ->
            _state.value = _state.value.copy(
                customer = customer.customer,
                project = customer.project,
                lastError = null,
            )
        }
        EyevueProtocol.parseVoiceAssistantStatus(frame)?.let { status ->
            _state.value = _state.value.copy(
                aiWakeWordEnabled = status.aiWakeWordEnabled,
                localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
            )
            if (!status.aiWakeWordEnabled) {
                send(
                    EyevueProtocol.buildSetVoiceAssistantStatusPacket(
                        localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
                        aiWakeWordEnabled = true,
                    ),
                    "enable AI wake word",
                )
            }
        }

        when (frame.commandId) {
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA_START -> if (client.voiceListener == null) {
                Log.i(TAG, "Eyevue AI wake word started a voice stream")
                _wakeWordEvents.tryEmit(Unit)
            }

            EyevueProtocol.CMD_RECEIVE_VOICE_ASSISTANT_STATE ->
                EyevueProtocol.parseVoiceAssistantState(frame)?.let { aiState ->
                    val wasActive = glassesAiSessionActive
                    glassesAiSessionActive = aiState.isActive
                    Log.i(
                        TAG,
                        "Eyevue AI session active=${aiState.isActive} hex=${hexOf(frame.payload)}",
                    )
                    // CY 03 reports "Hey Star" here instead of opening a voice stream itself, so the
                    // rising edge is the wake event; it must not fire again for the repeat frames
                    // the glasses send while the session stays open. The closing frame (`00 00 …`)
                    // reads as idle now, so the next wake is a rising edge again.
                    //
                    // The same frame is also the acknowledgement of `take AI photo` (it arrives right
                    // after the shutter). Treating that one as a wake started a voice query, whose
                    // "stop glasses AI audio" wrote 0x56 and cut the photo transfer at ~5 KB, so a
                    // capture in progress owns the frame instead.
                    if (!aiState.isActive || wasActive || client.voiceListener != null) {
                        return@let
                    }
                    if (GlassesPhotoCapture.isCapturing(DeviceClass.EYEVUE)) {
                        Log.i(TAG, "Eyevue AI session opened by the photo shutter — not a wake")
                    } else {
                        Log.i(TAG, "Eyevue AI wake word (0x45) — routing to the assistant")
                        _wakeWordEvents.tryEmit(Unit)
                    }
                }
            EyevueProtocol.CMD_GET_MEDIA_COUNT,
            EyevueProtocol.CMD_RECEIVE_THUMBNAIL_COUNT,
            -> parseU16(frame.payload)?.let { count ->
                _state.value = _state.value.copy(storageCount = count)
            }

            69 -> {
                if (frame.payload.size >= 3) {
                    _state.value = _state.value.copy(
                        isVideoRecording = frame.payload[2].toInt() == 1,
                        isAudioRecording = frame.payload[1].toInt() == 1,
                    )
                }
            }
        }
    }

    private fun parseU16(payload: ByteArray): Int? {
        if (payload.size < 2) return null
        return ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
    }

    private fun recordFrameForDiagnostics(frame: EyevueFrame) {
        synchronized(diagnosticsLock) {
            recentFrameIds.addLast("0x%02X(%d)".format(frame.commandId, frame.payload.size))
            while (recentFrameIds.size > DIAGNOSTIC_FRAME_HISTORY) recentFrameIds.removeFirst()
        }
    }

    /** Clears the counters so a failed AI photo reports only what that attempt received. */
    private fun resetPhotoDiagnostics() {
        synchronized(diagnosticsLock) {
            recentFrameIds.clear()
            unknownFrameIds.clear()
            aa15PacketCount = 0
            aa15LastSummary = "none"
            photoShutterSummary = "not requested"
        }
    }

    /**
     * One line for a failed AI photo: what the shutter write did, how many AA15 packets arrived
     * and which AA14 commands the link saw. `aa15Packets=0` means the glasses never opened the
     * photo stream (command mismatch); `aa15Packets>0` with `cmd=0x98` only means chunks came but
     * the end/JPEG was missing.
     */
    private fun photoDiagnostics(): String = synchronized(diagnosticsLock) {
        "eyevue diag: aa15Packets=$aa15PacketCount lastAA15=$aa15LastSummary " +
            "shutter=$photoShutterSummary aa14=[${recentFrameIds.joinToString(",")}]"
    }

    private fun hexOf(bytes: ByteArray, maxBytes: Int = 24): String {
        val shown = bytes.take(maxBytes).joinToString("") { "%02X".format(it) }
        return if (bytes.size > maxBytes) "$shown…(len=${bytes.size})" else shown
    }

    private fun updateError(message: String) {
        Log.w(TAG, message)
        _state.value = _state.value.copy(
            connectionLabel = "Eyevue error",
            lastError = message,
        )
    }
}
