package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.devices.GlassesPhotoLimits
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformUtcOffsetMinutes
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class EyevueFrame(val commandId: Int, val payload: ByteArray)

data class EyevueBattery(val percent: Int, val isCharging: Boolean)

data class EyevueCustomer(val project: String, val customer: String)

data class EyevueVoiceAssistantStatus(
    val localOfflineSpeechEnabled: Boolean,
    val aiWakeWordEnabled: Boolean,
)

/** The glasses' own AI session state, pushed on [EyevueProtocol.CMD_RECEIVE_VOICE_ASSISTANT_STATE]. */
data class EyevueVoiceAssistantState(val isActive: Boolean)

/**
 * Eyevue smart glasses BLE protocol, as the vendor app uses it.
 *
 * Datagram format: `[SOF_HI, 0x55, len_hi, len_lo, commandId, payload..., crc]` where
 * len = payload.size + 2 (command plus CRC, big-endian) and crc = (commandId + sum(payload)) & 0xFF.
 * GATT UUIDs are lowercase 128-bit strings.
 */
object EyevueProtocol {
    // Outbound (phone -> glasses): 0xAB55. Vendor Datagram calls this SOF_APP_BLE
    // and hardcodes it in convertLeHeaderToBytes.
    const val SOF_HI = 0xAB.toByte()
    const val SOF_LO = 0x55.toByte()
    // Inbound (glasses -> phone): 0xAC55. Vendor Datagram calls this SOF_BLE_APP
    // and only parses inbound frames with this header (recoverBytesToDatagram).
    const val INBOUND_SOF_HI = 0xAC.toByte()

    const val SERVICE_UUID = "0000aa12-0000-1000-8000-00805f9b34fb"
    const val COMMAND_WRITE_UUID = "0000aa13-0000-1000-8000-00805f9b34fb"
    const val COMMAND_NOTIFY_UUID = "0000aa14-0000-1000-8000-00805f9b34fb"
    const val PHOTO_NOTIFY_UUID = "0000aa15-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val CMD_BRIGHTNESS = 1
    const val CMD_RECORD_TIME = 2
    const val CMD_WEAR_DETECT = 4
    const val CMD_GET_CAPACITY = 22
    const val CMD_GET_BATTERY = 23
    const val CMD_TAKE_PHOTO = 34
    const val CMD_RECORD_VIDEO = 35
    const val CMD_STOP_RECORD = 36
    const val CMD_CONTROL_MUSIC = 49
    const val CMD_CONTROL_VOLUME = 50
    const val CMD_RECORD_AUDIO = 52
    const val CMD_GET_WIFI_INFO = 57
    const val CMD_GET_CUSTOMER = 100
    const val CMD_APP_LIVE = 103
    const val CMD_GET_DEVICE_STATUS = 72
    const val CMD_GET_DEVICE_INFO = 85
    const val CMD_GET_VOLUME = 105
    const val CMD_GET_MEDIA_COUNT = 64
    const val CMD_SET_TIME = 89
    const val CMD_FILE_DOWNLOAD_FINISH = 68
    const val CMD_GET_SUPPORT_FUNCTION = 149
    const val CMD_STOP_VOICE_RECOGNITION = 86
    /** Firmware APP2BLE_SET_RETRY_VOICE_TRANSFER: opens the glasses-mic Opus stream (0x46 notifies). */
    const val CMD_START_VOICE_STREAM = 87
    const val CMD_GET_VOICE_ASSISTANT_STATUS = 113
    const val CMD_SET_VOICE_ASSISTANT_STATUS = 114

    /**
     * The glasses' own AI session opened or closed. Captured on a CY 03 (TK80171) when the wearer
     * said "Hey Star": `AC-55-00-0C-45-00-00-00-00-00-01-00-00-00-00-00-46` opens at payload[5]=1 and
     * `AC-55-00-0C-45-00-00-00-00-00-00-00-00-00-00-00-45` closes it. This firmware sends it instead
     * of [CMD_RECEIVE_VOICE_DATA_START] (151) until the phone starts the audio stream.
     */
    const val CMD_RECEIVE_VOICE_ASSISTANT_STATE = 0x45

    const val CMD_RECEIVE_BATTERY = 83
    const val CMD_RECEIVE_WIFI_INFO = 37
    const val CMD_RECEIVE_THUMBNAIL_COUNT = 66
    const val CMD_RECEIVE_CUSTOMER = 100
    const val CMD_RECEIVE_VOICE_DATA = 70
    const val CMD_RECEIVE_VOICE_DATA_START = 151
    const val CMD_RECEIVE_VOICE_DATA_END = 153
    const val CMD_RECEIVE_PHOTO_DATA_START = 151
    const val CMD_RECEIVE_PHOTO_DATA = 152
    const val CMD_RECEIVE_PHOTO_DATA_END = 153

    const val CMD_START_LIVE = CMD_APP_LIVE

    const val PARAM_LIVE_AP = 0x30.toByte()    // '0'
    const val PARAM_LIVE_P2P = 0x31.toByte()   // '1'
    const val PARAM_DOWNLOAD_FINISH = 0x30.toByte()
    // Vendor fileDownloadFinish variants (qfc.stopP2pWifiConnect):
    // (48, 1) = done, keep glasses files; (48, 0) = done, CLEAR glasses files;
    // (49, downloadedCount) = partial transfer.
    const val PARAM_WIFI_FILE_DOWNLOAD_CLEAR = 0x00.toByte()
    const val PARAM_DOWNLOAD_FINISH_NUN = 0x31.toByte()
    // Vendor manual shutter = 48 ('0'): saves to glasses storage, flashes LED.
    // Vendor AI shutter = 49 ('1'): streams image back over Bluetooth.
    const val PARAM_PHOTO_THUMBNAIL = 0x30
    const val PARAM_PHOTO_HIGH_QUALITY = 0x31
    // Vendor startRecord/stopRecord both send value 0 (RECORD_VIDEO); the command
    // id (35 vs 36) distinguishes start from stop. Do not use 1 here.
    const val PARAM_RECORD_START = 0x00
    const val PARAM_RECORD_STOP = 0x00
    const val PARAM_AUDIO_START = 0x01
    const val PARAM_AUDIO_STOP = 0x00
    const val PARAM_WIFI_AP = 0x30
    const val PARAM_WIFI_P2P = 0x31

    fun buildDatagram(commandId: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(commandId in 0..0xFF) { "Eyevue command must fit in one byte" }
        require(payload.size <= 0xFFFD) { "Eyevue payload is too large" }
        val length = payload.size + 2
        val packet = ByteArray(5 + payload.size + 1)
        packet[0] = SOF_HI
        packet[1] = SOF_LO
        packet[2] = ((length shr 8) and 0xFF).toByte()
        packet[3] = (length and 0xFF).toByte()
        packet[4] = (commandId and 0xFF).toByte()
        payload.copyInto(packet, 5)
        packet[packet.size - 1] = crc(commandId, payload).toByte()
        return packet
    }

    /** Accepts both the outbound AB55 and the inbound AC55 header. */
    fun parseDatagram(packet: ByteArray): EyevueFrame {
        require(packet.size >= 6) { "Eyevue packet is too short" }
        require(isFrameStart(packet[0], packet[1])) { "Invalid Eyevue packet header" }
        val declaredLength = u16(packet[2], packet[3])
        require(declaredLength >= 2) { "Invalid Eyevue packet length: $declaredLength" }
        require(packet.size == declaredLength + 4) {
            "Eyevue packet length mismatch: declared=$declaredLength actual=${packet.size - 4}"
        }
        val commandId = packet[4].toInt() and 0xFF
        val payload = packet.copyOfRange(5, packet.size - 1)
        val expectedCrc = crc(commandId, payload)
        val actualCrc = packet.last().toInt() and 0xFF
        require(actualCrc == expectedCrc) { "Eyevue CRC mismatch: expected=$expectedCrc actual=$actualCrc" }
        return EyevueFrame(commandId, payload)
    }

    internal fun isFrameStart(first: Byte, second: Byte): Boolean =
        (first == SOF_HI || first == INBOUND_SOF_HI) && second == SOF_LO

    fun crc(commandId: Int, payload: ByteArray): Int {
        var result = commandId and 0xFF
        payload.forEach { result += it.toInt() and 0xFF }
        return result and 0xFF
    }

    fun valuePacket(commandId: Int, value: Int): ByteArray =
        buildDatagram(commandId, byteArrayOf((value and 0xFF).toByte()))

    fun twoValuePacket(commandId: Int, first: Int, second: Int): ByteArray =
        buildDatagram(commandId, byteArrayOf((first and 0xFF).toByte(), (second and 0xFF).toByte()))

    fun buildGetCustomerPacket(): ByteArray = buildDatagram(CMD_GET_CUSTOMER)
    fun buildGetBatteryPacket(): ByteArray = valuePacket(CMD_GET_BATTERY, 0)
    fun buildGetCapacityPacket(): ByteArray = valuePacket(CMD_GET_CAPACITY, 0)
    fun buildGetDeviceStatusPacket(): ByteArray = valuePacket(CMD_GET_DEVICE_STATUS, 0)
    fun buildGetDeviceInfoPacket(): ByteArray = valuePacket(CMD_GET_DEVICE_INFO, 0)
    fun buildGetMediaCountPacket(): ByteArray = valuePacket(CMD_GET_MEDIA_COUNT, 0)
    fun buildGetVolumePacket(): ByteArray = valuePacket(CMD_GET_VOLUME, 0)

    fun buildGetWifiInfoPacket(p2p: Boolean = false): ByteArray =
        valuePacket(CMD_GET_WIFI_INFO, if (p2p) PARAM_WIFI_P2P else PARAM_WIFI_AP)

    fun buildPhotoPacket(highQuality: Boolean): ByteArray =
        valuePacket(CMD_TAKE_PHOTO, if (highQuality) PARAM_PHOTO_HIGH_QUALITY else PARAM_PHOTO_THUMBNAIL)

    fun buildStartVideoPacket(): ByteArray = valuePacket(CMD_RECORD_VIDEO, PARAM_RECORD_START)
    fun buildStopVideoPacket(): ByteArray = valuePacket(CMD_STOP_RECORD, PARAM_RECORD_STOP)

    fun buildAudioPacket(start: Boolean): ByteArray =
        valuePacket(CMD_RECORD_AUDIO, if (start) PARAM_AUDIO_START else PARAM_AUDIO_STOP)

    fun buildFinishTransferPacket(): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH, 0x01))

    /**
     * Successful sync: tell the glasses to delete the transferred files,
     * mirroring vendor stopP2pWifiConnect when downloaded == total.
     * Without this the glasses keep everything and the count never drops.
     */
    fun buildFinishTransferAndClearPacket(): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH, PARAM_WIFI_FILE_DOWNLOAD_CLEAR))

    /** Partial sync: report how many files arrived, glasses keep the rest. */
    fun buildFinishTransferPartialPacket(downloaded: Int): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH_NUN, (downloaded and 0xFF).toByte()))

    fun buildWearDetectionPacket(enabled: Boolean): ByteArray =
        valuePacket(CMD_WEAR_DETECT, if (enabled) 0x31 else 0x30)

    fun buildStopVoiceRecognitionPacket(): ByteArray = valuePacket(CMD_STOP_VOICE_RECOGNITION, 0)

    /** `AB 55 00 03 57 00 57`: the glasses stream their microphone as 40-byte Opus packets. */
    fun buildStartVoiceStreamPacket(): ByteArray = valuePacket(CMD_START_VOICE_STREAM, 0)

    fun buildGetVoiceAssistantStatusPacket(): ByteArray = valuePacket(CMD_GET_VOICE_ASSISTANT_STATUS, 0)

    fun buildSetVoiceAssistantStatusPacket(
        localOfflineSpeechEnabled: Boolean,
        aiWakeWordEnabled: Boolean,
    ): ByteArray {
        var value = if (localOfflineSpeechEnabled) 0 else 1
        if (!aiWakeWordEnabled) value = value or 2
        return valuePacket(CMD_SET_VOICE_ASSISTANT_STATUS, value)
    }

    fun buildRecordDurationPacket(seconds: Int): ByteArray =
        twoValuePacket(CMD_RECORD_TIME, seconds shr 8, seconds)

    /** Sets the glasses clock to the device's local wall time at [epochMillis]. */
    fun buildSetTimePacket(
        epochMillis: Long = platformCurrentTimeMillis(),
        utcOffsetMinutes: Int = platformUtcOffsetMinutes(epochMillis),
    ): ByteArray {
        val local = epochMillis + utcOffsetMinutes * 60_000L
        val days = local.floorDiv(86_400_000L)
        val secondOfDay = (local.mod(86_400_000L) / 1000L).toInt()
        // Proleptic Gregorian date from days since 1970-01-01 (H. Hinnant, civil_from_days).
        val z = days + 719_468L
        val era = z.floorDiv(146_097L)
        val dayOfEra = z - era * 146_097L
        val yearOfEra = (dayOfEra - dayOfEra / 1_460L + dayOfEra / 36_524L - dayOfEra / 146_096L) / 365L
        val dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L)
        val shiftedMonth = (5L * dayOfYear + 2L) / 153L
        val day = (dayOfYear - (153L * shiftedMonth + 2L) / 5L + 1L).toInt()
        val month = (if (shiftedMonth < 10L) shiftedMonth + 3L else shiftedMonth - 9L).toInt()
        val year = (yearOfEra + era * 400L + if (month <= 2) 1L else 0L).toInt()
        return buildSetTimePacket(year, month, day, secondOfDay / 3600, secondOfDay / 60 % 60, secondOfDay % 60)
    }

    /** Local calendar fields (month 1-12). */
    fun buildSetTimePacket(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): ByteArray =
        buildDatagram(
            CMD_SET_TIME,
            byteArrayOf((year - 2000).toByte(), month.toByte(), day.toByte(), hour.toByte(), minute.toByte(), second.toByte()),
        )

    /**
     * Battery replies arrive in three shapes, all seen on real hardware:
     * - ASCII digits, as the `CY 03` (TK80171) firmware answers `CMD_GET_BATTERY`:
     *   `AC-55-00-05-17-39-33-00-83` carries `'9','3'` = 93%.
     * - Packed BCD nibbles (`0x07, 0x05` = 75%), the shape earlier Eyevue units use.
     * - A single binary byte (0-100) for boards that skip the second digit.
     * Anything unreadable returns null instead of throwing, so one odd reply cannot break the link.
     */
    fun parseBattery(frame: EyevueFrame): EyevueBattery? = when (frame.commandId) {
        CMD_GET_BATTERY -> decodeGetBattery(frame.payload)
        // payload[0] is the charging flag; the level follows as one byte or as two ASCII digits.
        CMD_RECEIVE_BATTERY -> decodeReceivePercent(frame.payload)?.let { percent ->
            EyevueBattery(percent = percent, isCharging = frame.payload[0].toInt() == 1)
        }
        else -> null
    }

    private fun decodeGetBattery(payload: ByteArray): EyevueBattery? {
        val percent = when {
            payload.size >= 2 -> decodeTwoBytePercent(payload[0], payload[1])
            payload.size == 1 -> (payload[0].toInt() and 0xFF).takeIf { it in 0..100 }
            else -> null
        } ?: return null
        return EyevueBattery(percent = percent, isCharging = payload.getOrNull(2)?.toInt() == 1)
    }

    /** ASCII two-digit level (`'9','3'`) first, then packed BCD (`0x07,0x05`); null when out of range. */
    private fun decodeTwoBytePercent(first: Byte, second: Byte): Int? {
        val high = first.toInt() and 0xFF
        val low = second.toInt() and 0xFF
        if (high in ASCII_ZERO..ASCII_NINE && low in ASCII_ZERO..ASCII_NINE) {
            return (high - ASCII_ZERO) * 10 + (low - ASCII_ZERO)
        }
        val bcd = (high and 0x0F) * 10 + (low and 0x0F)
        return bcd.takeIf { it in 0..100 }
    }

    private fun decodeReceivePercent(payload: ByteArray): Int? {
        if (payload.size < 2) return null
        val level = payload[1].toInt() and 0xFF
        val extra = payload.getOrNull(2)?.toInt()?.and(0xFF)
        if (level in ASCII_ZERO..ASCII_NINE && extra != null && extra in ASCII_ZERO..ASCII_NINE) {
            return (level - ASCII_ZERO) * 10 + (extra - ASCII_ZERO)
        }
        return level.takeIf { it in 0..100 }
    }

    fun parseWifiSsid(frame: EyevueFrame): String? {
        if (frame.commandId != CMD_RECEIVE_WIFI_INFO || frame.payload.isEmpty()) return null
        return frame.payload.decodeToString().trim { it <= ' ' || it == '\u0000' }.takeIf { it.isNotBlank() }
    }

    fun parseCustomer(frame: EyevueFrame): EyevueCustomer? {
        if (frame.commandId != CMD_RECEIVE_CUSTOMER || frame.payload.size < 8) return null
        fun readPart(offset: Int): String =
            frame.payload.copyOfRange(offset, offset + 4).filter { it.toInt() != 0 }.toByteArray().decodeToString()
        return EyevueCustomer(project = readPart(0), customer = readPart(4))
    }

    /**
     * Reads the AI-session notification. Payload byte 0 is the session flag: the CY 03 frames of the
     * 2026-11-30 field log are `01 00 00 00 00 00 00 01 00 00` while the glasses' AI session is open
     * and `00 00 00 00 00 00 00 01 00 00` once it closes, so byte 7 is set in both and must not decide
     * anything. Byte 9 is also set in some closing frames (`… 00 01`) that arrive with a media/Wi-Fi
     * sync. Treating "any set byte" as active read every closing frame as a wake, which left the app
     * believing the session was still open and stopped "Hey Star" from answering (09:38 log); an
     * earlier capture of this firmware put the flag at byte 5 instead, so that offset still counts.
     */
    fun parseVoiceAssistantState(frame: EyevueFrame): EyevueVoiceAssistantState? {
        if (frame.commandId != CMD_RECEIVE_VOICE_ASSISTANT_STATE) return null
        if (frame.payload.isEmpty()) return null
        // Offset the same session flag arrived at in the first CY 03 capture of this firmware.
        val legacyIndex = 5
        val sessionFlag = frame.payload[0].toInt() and 0xFF
        val legacyFlag = frame.payload.getOrNull(legacyIndex)?.toInt()?.and(0xFF) ?: 0
        return EyevueVoiceAssistantState(isActive = sessionFlag != 0 || legacyFlag != 0)
    }

    fun parseVoiceAssistantStatus(frame: EyevueFrame): EyevueVoiceAssistantStatus? {
        if (frame.commandId != CMD_GET_VOICE_ASSISTANT_STATUS || frame.payload.isEmpty()) return null
        val value = frame.payload[0].toInt() and 0xFF
        return EyevueVoiceAssistantStatus(
            localOfflineSpeechEnabled = value and 1 == 0,
            aiWakeWordEnabled = value and 2 == 0,
        )
    }

    /** Start Live streaming over AP mode. */
    fun buildStartLiveApPacket(): ByteArray = buildDatagram(CMD_APP_LIVE, byteArrayOf(PARAM_LIVE_AP))

    /** Start Live streaming over P2P mode. */
    fun buildStartLiveP2pPacket(): ByteArray = buildDatagram(CMD_APP_LIVE, byteArrayOf(PARAM_LIVE_P2P))

    /** Stop live stream / complete file transfer. */
    fun buildExitLivePacket(): ByteArray = buildFinishTransferPacket()

    /** Homescreen/manual shutter `AB 55 00 03 22 30 52`: saves to glasses storage and flashes the LED. */
    fun buildManualPhotoPacket(): ByteArray = buildPhotoPacket(highQuality = false)

    /** AI shutter `AB 55 00 03 22 31 53`: streams the image back over Bluetooth instead of saving. */
    fun buildAiPhotoPacket(): ByteArray = buildPhotoPacket(highQuality = true)

    /** Homescreen photo snapshot (manual shutter). */
    fun buildTakePhotoPacket(): ByteArray = buildManualPhotoPacket()

    /** Start video recording. */
    fun buildRecordVideoPacket(): ByteArray = buildStartVideoPacket()

    /** Stop video recording. */
    fun buildStopRecordPacket(): ByteArray = buildStopVideoPacket()

    /** Primary HTTP index URL (SK series P2P XML index). */
    fun mediaIndexUrl(deviceIp: String) = "http://$deviceIp/?custom=1&cmd=3001&par=1"

    /** Filenames from the glasses' XML index (NAME/FPATH tags) or a plain list. */
    fun parseMediaList(content: String): List<String> {
        val tagged = Regex("<(?:NAME|FPATH)>([^<]+)</(?:NAME|FPATH)>", RegexOption.IGNORE_CASE)
            .findAll(content)
            .map { it.groupValues[1].trim() }
            .toList()
        val candidates = tagged.ifEmpty { content.lines().map(String::trim) }
        return candidates
            .filter { name -> MEDIA_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) } }
            .map { it.substringAfterLast('\\').substringAfterLast('/') }
            .distinct()
    }

    private val MEDIA_EXTENSIONS = listOf(".jpg", ".jpeg", ".mp4", ".opus")

    private const val ASCII_ZERO = 0x30
    private const val ASCII_NINE = 0x39

    private fun u16(high: Byte, low: Byte) = ((high.toInt() and 0xFF) shl 8) or (low.toInt() and 0xFF)
}

/** Buffers BLE notifications so frames split across ATT packets decode safely. */
class EyevueFrameDecoder {
    private var buffer = ByteArray(0)

    fun append(chunk: ByteArray): List<EyevueFrame> {
        if (chunk.isEmpty()) return emptyList()
        val bytes = buffer + chunk
        val frames = mutableListOf<EyevueFrame>()
        var cursor = 0
        while (true) {
            while (cursor + 1 < bytes.size && !EyevueProtocol.isFrameStart(bytes[cursor], bytes[cursor + 1])) {
                cursor++
            }
            if (bytes.size - cursor < 4) break
            val length = ((bytes[cursor + 2].toInt() and 0xFF) shl 8) or (bytes[cursor + 3].toInt() and 0xFF)
            if (length < 2) {
                cursor++
                continue
            }
            val frameSize = length + 4
            if (bytes.size - cursor < frameSize) break
            runCatching { EyevueProtocol.parseDatagram(bytes.copyOfRange(cursor, cursor + frameSize)) }
                .onSuccess(frames::add)
            cursor += frameSize
        }
        buffer = bytes.copyOfRange(cursor, bytes.size)
        return frames
    }

    fun reset() {
        buffer = ByteArray(0)
    }
}

/**
 * Reassembles the AA15 photo stream used by the vendor's AI-photo path.
 *
 * Wire layout of every AA15 packet (the header is byte-swapped against the AA14 datagram):
 * `52 58 len_hi len_lo cmd payload... crc 58 52`. The `0x97` start packet carries a four-byte
 * address plus the image size, each `0x98` chunk carries a four-byte chunk address followed by image
 * bytes (496 per packet on a CY 03), and `0x99` closes the stream.
 *
 * A CY 03 does not always send the `0x97` header: the 2026-11-30 field log shows two streams that
 * began with a `0x98` chunk at address 0 (the vendor `Star Glasses` app always gets the header).
 * Such a stream still assembles here, and a chunk whose bytes already end with the JPEG EOI marker
 * completes the image even when the closing `0x99` packet never arrives.
 */
class EyevuePhotoAssembler(private val maxImageBytes: Int = GlassesPhotoLimits.MAX_IMAGE_BYTES) {
    private val lock = SynchronizedObject()
    private val chunks = mutableListOf<ByteArray>()
    private var size = 0
    private var receiving = false

    /** Image size the glasses announced in `0x97` (0 when the stream started without one). */
    private var declaredSize = 0

    /** Total bytes received so far in the current stream (0 when idle). */
    val assembledBytes: Int
        get() = synchronized(lock) { size }

    /** Image size the glasses announced for the running stream, or 0 when it sent no header. */
    val declaredImageBytes: Int
        get() = synchronized(lock) { declaredSize }

    fun append(packet: ByteArray): ByteArray? {
        return synchronized(lock) {
            if (packet.size < 8) return null
            val payloadEnd = packet.size - TRAILER_BYTES
            when (packet[4].toInt() and 0xFF) {
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START -> {
                    clear()
                    receiving = true
                    declaredSize = declaredImageSize(packet, payloadEnd)
                    null
                }
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA -> {
                    if (payloadEnd <= IMAGE_START) return null
                    // Each photo-data payload starts with a four-byte chunk address.
                    val chunkStart = chunkAddress(packet)
                    if (!receiving) {
                        // No 0x97 header: the first chunk (address 0) opens the image itself.
                        if (chunkStart != 0) return null
                        clear()
                        receiving = true
                        declaredSize = 0
                    } else if (chunkStart == 0) {
                        // A new image began without a header packet; keep only the new one.
                        clear()
                    }
                    val length = payloadEnd - IMAGE_START
                    if (size + length > maxImageBytes) {
                        reset()
                        return null
                    }
                    chunks += packet.copyOfRange(IMAGE_START, payloadEnd)
                    size += length
                    // The glasses sometimes close the image without sending 0x99.
                    completeIfJpegEnds()
                }
                EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END -> {
                    if (!receiving) return null
                    complete()
                }
                else -> null
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            receiving = false
            clear()
        }
    }

    private fun completeIfJpegEnds(): ByteArray? {
        val last = chunks.lastOrNull() ?: return null
        // The glasses can close the image without a 0x99 packet, and the chunk that holds the EOI
        // marker may be followed by a few padding bytes. Only the chunk tail is inspected, so an
        // embedded thumbnail's EOI deep inside the data never ends the image.
        val limit = maxOf(1, last.size - JPEG_END_TAIL_BYTES)
        for (index in last.size - 1 downTo limit) {
            if (last[index - 1] == 0xFF.toByte() && last[index] == 0xD9.toByte()) return complete()
        }
        return null
    }

    private fun complete(): ByteArray? {
        receiving = false
        val image = ByteArray(size)
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(image, offset)
            offset += chunk.size
        }
        clear()
        val trimmed = trimToJpegEnd(image)
        return trimmed.takeIf { it.isNotEmpty() }
    }

    /** The last EOI marker is the real end; anything after it is chunk padding. */
    private fun trimToJpegEnd(image: ByteArray): ByteArray {
        if (image.size < 2) return image
        for (index in image.size - 1 downTo 1) {
            if (image[index - 1] == 0xFF.toByte() && image[index] == 0xD9.toByte()) {
                return image.copyOfRange(0, index + 1)
            }
        }
        return image
    }

    private fun declaredImageSize(packet: ByteArray, payloadEnd: Int): Int {
        // 0x97 payload: four-byte address, two-byte image size, one flag byte.
        if (payloadEnd < IMAGE_START) return 0
        return ((packet[IMAGE_START - 2].toInt() and 0xFF) shl 8) or (packet[IMAGE_START - 1].toInt() and 0xFF)
    }

    private fun chunkAddress(packet: ByteArray): Int =
        ((packet[5].toInt() and 0xFF) shl 24) or
            ((packet[6].toInt() and 0xFF) shl 16) or
            ((packet[7].toInt() and 0xFF) shl 8) or
            (packet[8].toInt() and 0xFF)

    private fun clear() {
        chunks.clear()
        size = 0
        declaredSize = 0
    }

    private companion object {
        /** `52 58 len len cmd` plus the four-byte chunk address in front of the image bytes. */
        const val IMAGE_START = 9

        /** CRC byte plus the `58 52` trailer. */
        const val TRAILER_BYTES = 3

        /** How far back from a chunk's end the JPEG EOI marker may sit (padding tolerance). */
        const val JPEG_END_TAIL_BYTES = 8
    }
}
