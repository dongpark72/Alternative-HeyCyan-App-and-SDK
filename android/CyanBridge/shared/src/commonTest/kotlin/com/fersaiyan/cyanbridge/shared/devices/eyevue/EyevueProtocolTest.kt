package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EyevueProtocolTest {
    @Test
    fun livePacketsMatchVendorFrames() {
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x67, 0x30, 0x97.toByte()),
            EyevueProtocol.buildStartLiveApPacket(),
        )
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x67, 0x31, 0x98.toByte()),
            EyevueProtocol.buildStartLiveP2pPacket(),
        )
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x04, 0x44, 0x30, 0x01, 0x75),
            EyevueProtocol.buildFinishTransferPacket(),
        )
    }

    @Test
    fun photoPacketsMatchVendorShutters() {
        // Homescreen/manual: command 34 + 48, CRC = (34 + 48) & 0xFF = 82.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x22, 0x30, 0x52),
            EyevueProtocol.buildManualPhotoPacket(),
        )
        // AI: command 34 + 49, CRC = (34 + 49) & 0xFF = 83.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x22, 0x31, 0x53.toByte()),
            EyevueProtocol.buildAiPhotoPacket(),
        )
        // Homescreen default must be the manual shutter, not the AI shutter.
        assertContentEquals(
            EyevueProtocol.buildManualPhotoPacket(),
            EyevueProtocol.buildTakePhotoPacket(),
        )
    }

    @Test
    fun videoPacketsMatchVendorStartStop() {
        // Vendor startRecord/stopRecord both send value 0; command id differs.
        // Start: command 35 + 0, CRC = 35. Stop: command 36 + 0, CRC = 36.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x23, 0x00, 0x23),
            EyevueProtocol.buildStartVideoPacket(),
        )
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x24, 0x00, 0x24),
            EyevueProtocol.buildStopVideoPacket(),
        )
    }

    @Test
    fun finishPacketsMatchVendorCleanup() {
        // Vendor stopP2pWifiConnect: (48, 1) keep, (48, 0) clear, (49, n) partial.
        // CRCs: (68+48+1)=117=0x75, (68+48+0)=116=0x74, (68+49+45)=162=0xA2.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x04, 0x44, 0x30, 0x01, 0x75),
            EyevueProtocol.buildFinishTransferPacket(),
        )
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x04, 0x44, 0x30, 0x00, 0x74),
            EyevueProtocol.buildFinishTransferAndClearPacket(),
        )
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x04, 0x44, 0x31, 0x2D, 0xA2.toByte()),
            EyevueProtocol.buildFinishTransferPartialPacket(45),
        )
    }

    @Test
    fun decoderHandlesFragmentedFrames() {
        val decoder = EyevueFrameDecoder()
        val packet = EyevueProtocol.buildStartLiveP2pPacket()

        assertTrue(decoder.append(packet.copyOfRange(0, 3)).isEmpty())
        val frames = decoder.append(packet.copyOfRange(3, packet.size))

        assertEquals(1, frames.size)
        assertEquals(EyevueProtocol.CMD_APP_LIVE, frames.single().commandId)
        assertContentEquals(byteArrayOf(0x31), frames.single().payload)
    }

    @Test
    fun parserRejectsCorruptCrc() {
        val packet = EyevueProtocol.buildStartLiveApPacket().also { it[it.lastIndex] = 0 }

        assertFailsWith<IllegalArgumentException> { EyevueProtocol.parseDatagram(packet) }
    }

    @Test
    fun parsesBatteryAndWifiResponses() {
        val battery = EyevueProtocol.parseBattery(
            EyevueFrame(EyevueProtocol.CMD_GET_BATTERY, byteArrayOf(0x07, 0x05, 0x01)),
        )
        assertEquals(75, battery?.percent)
        assertTrue(battery?.isCharging == true)

        val wifi = EyevueProtocol.parseWifiSsid(
            EyevueFrame(EyevueProtocol.CMD_RECEIVE_WIFI_INFO, "Eyevue-AP\u0000".encodeToByteArray()),
        )
        assertEquals("Eyevue-AP", wifi)
    }

    @Test
    fun parsesGlassesAiSessionNotification() {
        // Real CY 03 frames from the 2026-11-30 field log. Byte 0 is the session flag and byte 7 is
        // set in the opening AND the closing frame, so the closing one must not read as a wake.
        val opened = EyevueProtocol.parseDatagram(
            byteArrayOf(
                0xAC.toByte(), 0x55, 0x00, 0x0C, 0x45, 0x01, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x01, 0x00, 0x00, 0x47,
            ),
        )
        assertEquals(EyevueProtocol.CMD_RECEIVE_VOICE_ASSISTANT_STATE, opened.commandId)
        assertEquals(true, EyevueProtocol.parseVoiceAssistantState(opened)?.isActive)

        // The closing frame the glasses send when the session ends (`09:32:54`, `09:39:38`).
        val closed = EyevueProtocol.parseDatagram(
            byteArrayOf(
                0xAC.toByte(), 0x55, 0x00, 0x0C, 0x45, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x01, 0x00, 0x00, 0x46,
            ),
        )
        assertEquals(false, EyevueProtocol.parseVoiceAssistantState(closed)?.isActive)

        // A closing frame that arrives with the media Wi-Fi sync sets byte 9 too (`09:39:12`).
        val closedDuringMediaSync = EyevueProtocol.parseDatagram(
            byteArrayOf(
                0xAC.toByte(), 0x55, 0x00, 0x0C, 0x45, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x01, 0x00, 0x01, 0x47,
            ),
        )
        assertEquals(false, EyevueProtocol.parseVoiceAssistantState(closedDuringMediaSync)?.isActive)

        // The first capture of this firmware reported the same flag at byte 5; keep reading it.
        val legacyOpened = EyevueProtocol.parseDatagram(
            byteArrayOf(
                0xAC.toByte(), 0x55, 0x00, 0x0C, 0x45, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x01, 0x00, 0x00, 0x00, 0x00, 0x46,
            ),
        )
        assertEquals(true, EyevueProtocol.parseVoiceAssistantState(legacyOpened)?.isActive)

        // Unrelated commands and an empty payload are not a wake.
        assertEquals(null, EyevueProtocol.parseVoiceAssistantState(EyevueFrame(EyevueProtocol.CMD_GET_BATTERY, byteArrayOf(0x01))))
        assertEquals(null, EyevueProtocol.parseVoiceAssistantState(EyevueFrame(EyevueProtocol.CMD_RECEIVE_VOICE_ASSISTANT_STATE, byteArrayOf())))
    }

    @Test
    fun stopVoiceIsNeverWrittenWhileAPhotoStreams() {
        // The 0x56 write is what cut the AI photo transfer at ~5 KB, so the capture lock wins.
        assertEquals(
            false,
            EyevueAiSessionPolicy.shouldWriteStopVoice(nowMs = 10_000L, lastStopVoiceAtMs = null, capturingPhoto = true),
        )
        assertEquals(
            false,
            EyevueAiSessionPolicy.shouldWriteStopVoice(nowMs = 10_000L, lastStopVoiceAtMs = 1_000L, capturingPhoto = true),
        )
    }

    @Test
    fun stopVoiceDropsOnlyTheDuplicateThatFollowsAWake() {
        // One wake sent its 0x56; the voice query that follows arrives 31 ms later (09:32:41 log).
        assertEquals(
            true,
            EyevueAiSessionPolicy.shouldWriteStopVoice(nowMs = 10_000L, lastStopVoiceAtMs = null, capturingPhoto = false),
        )
        assertEquals(
            false,
            EyevueAiSessionPolicy.shouldWriteStopVoice(nowMs = 10_031L, lastStopVoiceAtMs = 10_000L, capturingPhoto = false),
        )
        assertEquals(
            false,
            EyevueAiSessionPolicy.shouldWriteStopVoice(
                nowMs = 10_000L + EyevueAiSessionPolicy.STOP_VOICE_DUPLICATE_WINDOW_MS - 1,
                lastStopVoiceAtMs = 10_000L,
                capturingPhoto = false,
            ),
        )
        // A later wake, and the close that follows every AI photo, still go out.
        assertEquals(
            true,
            EyevueAiSessionPolicy.shouldWriteStopVoice(
                nowMs = 10_000L + EyevueAiSessionPolicy.STOP_VOICE_DUPLICATE_WINDOW_MS,
                lastStopVoiceAtMs = 10_000L,
                capturingPhoto = false,
            ),
        )
        assertEquals(
            true,
            EyevueAiSessionPolicy.shouldWriteStopVoice(nowMs = 40_000L, lastStopVoiceAtMs = 10_000L, capturingPhoto = false),
        )
    }

    @Test
    fun parsesInboundAc55FramesFromHardware() {
        // Real bytes captured from the glasses over AA14. Inbound frames use
        // AC55 (vendor SOF_BLE_APP), not the AB55 we send outbound.
        // Battery reply: command 23, payload 38 32 00 -> 82%, not charging.
        // CRC check: (23 + 0x38 + 0x32 + 0x00) & 0xFF = 129 = 0x81.
        val batteryBytes = byteArrayOf(
            0xAC.toByte(), 0x55, 0x00, 0x05, 0x17, 0x38, 0x32, 0x00, 0x81.toByte(),
        )
        val batteryFrame = EyevueProtocol.parseDatagram(batteryBytes)
        assertEquals(EyevueProtocol.CMD_GET_BATTERY, batteryFrame.commandId)
        val battery = EyevueProtocol.parseBattery(batteryFrame)
        assertEquals(82, battery?.percent)
        assertEquals(false, battery?.isCharging)

        // Thumbnail-count reply: command 66, payload 00 2D -> 45 files.
        // CRC check: (66 + 0x00 + 0x2D) & 0xFF = 111 = 0x6F.
        val countBytes = byteArrayOf(
            0xAC.toByte(), 0x55, 0x00, 0x04, 0x42, 0x00, 0x2D, 0x6F,
        )
        val countFrame = EyevueProtocol.parseDatagram(countBytes)
        assertEquals(EyevueProtocol.CMD_RECEIVE_THUMBNAIL_COUNT, countFrame.commandId)
        assertContentEquals(byteArrayOf(0x00, 0x2D), countFrame.payload)

        // The streaming decoder must also accept the inbound header.
        val decoder = EyevueFrameDecoder()
        val frames = decoder.append(countBytes)
        assertEquals(1, frames.size)
        assertEquals(EyevueProtocol.CMD_RECEIVE_THUMBNAIL_COUNT, frames.single().commandId)
    }

    @Test
    fun parsesCy03AsciiBatteryReplies() {
        // Real CY 03 (TK80171) bytes from btsnoop_hci.log over AA14:
        // AC-55-00-05-17-39-33-00-83 answers CMD_GET_BATTERY with ASCII '9','3' = 93%.
        val getBattery = EyevueProtocol.parseDatagram(
            byteArrayOf(0xAC.toByte(), 0x55, 0x00, 0x05, 0x17, 0x39, 0x33, 0x00, 0x83.toByte()),
        )
        assertEquals(EyevueProtocol.CMD_GET_BATTERY, getBattery.commandId)
        assertEquals(93, EyevueProtocol.parseBattery(getBattery)?.percent)
        assertEquals(false, EyevueProtocol.parseBattery(getBattery)?.isCharging)

        // AC-55-00-04-53-00-5C-AF is the periodic push: charging 0, 0x5C = 92%.
        val pushed = EyevueProtocol.parseDatagram(
            byteArrayOf(0xAC.toByte(), 0x55, 0x00, 0x04, 0x53, 0x00, 0x5C, 0xAF.toByte()),
        )
        assertEquals(EyevueProtocol.CMD_RECEIVE_BATTERY, pushed.commandId)
        assertEquals(92, EyevueProtocol.parseBattery(pushed)?.percent)
        assertEquals(false, EyevueProtocol.parseBattery(pushed)?.isCharging)
    }

    @Test
    fun batteryParsingToleratesBinaryAndOddPayloads() {
        // A single binary byte instead of two digits.
        val singleByte = EyevueFrame(EyevueProtocol.CMD_GET_BATTERY, byteArrayOf(0x5D))
        assertEquals(93, EyevueProtocol.parseBattery(singleByte)?.percent)

        // A pushed reply that carries the level as ASCII digits after the charging flag.
        val asciiPush = EyevueFrame(EyevueProtocol.CMD_RECEIVE_BATTERY, byteArrayOf(0x01, 0x39, 0x33))
        assertEquals(93, EyevueProtocol.parseBattery(asciiPush)?.percent)
        assertEquals(true, EyevueProtocol.parseBattery(asciiPush)?.isCharging)

        // Unreadable or out-of-range values are ignored (null), never thrown.
        assertEquals(null, EyevueProtocol.parseBattery(EyevueFrame(EyevueProtocol.CMD_RECEIVE_BATTERY, byteArrayOf(0x00, 0xFF.toByte()))))
        assertEquals(null, EyevueProtocol.parseBattery(EyevueFrame(EyevueProtocol.CMD_GET_BATTERY, byteArrayOf())))
        assertEquals(null, EyevueProtocol.parseBattery(EyevueFrame(EyevueProtocol.CMD_GET_BATTERY, byteArrayOf(0xFF.toByte()))))
    }

    @Test
    fun voiceAssistantPacketsMatchVendorBitFlags() {
        assertContentEquals(
            EyevueProtocol.valuePacket(EyevueProtocol.CMD_SET_VOICE_ASSISTANT_STATUS, 1),
            EyevueProtocol.buildSetVoiceAssistantStatusPacket(
                localOfflineSpeechEnabled = false,
                aiWakeWordEnabled = true,
            ),
        )
        val status = EyevueProtocol.parseVoiceAssistantStatus(
            EyevueFrame(EyevueProtocol.CMD_GET_VOICE_ASSISTANT_STATUS, byteArrayOf(1)),
        )
        assertEquals(false, status?.localOfflineSpeechEnabled)
        assertEquals(true, status?.aiWakeWordEnabled)
    }

    @Test
    fun photoAssemblerRemovesChunkAddressAndJoinsImageBytes() {
        val assembler = EyevuePhotoAssembler()
        assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START))
        assertEquals(null, assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, byteArrayOf(0, 0, 0, 1, 0xFF.toByte(), 0xD8.toByte()))))
        // The chunk that carries the JPEG EOI marker completes the image even before 0x99 arrives.
        assertContentEquals(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            assembler
                .append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, byteArrayOf(0, 0, 0, 2, 0xFF.toByte(), 0xD9.toByte()))),
        )
        assertEquals(null, assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END)))
    }

    @Test
    fun photoAssemblerStillCompletesOnEndPacket() {
        val assembler = EyevuePhotoAssembler()
        assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START))
        assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, byteArrayOf(0, 0, 0, 0, 0xFF.toByte(), 0xD8.toByte(), 7)))
        assertContentEquals(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7),
            assembler.append(photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END)),
        )
    }

    @Test
    fun setTimeUsesLocalWallClockFields() {
        // 2026-03-01T01:02:03Z at UTC-03:00 is 2026-02-28 22:02:03 local.
        val epochMillis = 1_772_326_923_000L
        assertContentEquals(
            EyevueProtocol.buildSetTimePacket(2026, 2, 28, 22, 2, 3),
            EyevueProtocol.buildSetTimePacket(epochMillis, utcOffsetMinutes = -180),
        )
        // Leap day, positive offset: 2024-02-29T23:30:00Z at +01:00 is 2024-03-01 00:30:00.
        assertContentEquals(
            EyevueProtocol.buildSetTimePacket(2024, 3, 1, 0, 30, 0),
            EyevueProtocol.buildSetTimePacket(1_709_249_400_000L, utcOffsetMinutes = 60),
        )
    }

    @Test
    fun parsesCustomerAndMediaIndex() {
        val customer = EyevueProtocol.parseCustomer(
            EyevueFrame(EyevueProtocol.CMD_RECEIVE_CUSTOMER, "SK01\u0000\u0000AB".encodeToByteArray() + byteArrayOf(0, 0)),
        )
        assertEquals(EyevueCustomer(project = "SK01", customer = "AB"), customer)
        assertEquals("http://192.168.1.254/?custom=1&cmd=3001&par=1", EyevueProtocol.mediaIndexUrl("192.168.1.254"))
    }

    private fun photoPacket(commandId: Int, payload: ByteArray = byteArrayOf()): ByteArray =
        byteArrayOf(0xAB.toByte(), 0x55, 0, 0, commandId.toByte()) + payload + byteArrayOf(0, 0, 0)

    /** An AA15 photo chunk as the glasses send it: header, four-byte address, image bytes, trailer. */
    private fun photoChunk(address: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0x52, 0x58, 0, 0, EyevueProtocol.CMD_RECEIVE_PHOTO_DATA.toByte()) +
            byteArrayOf(
                (address shr 24).toByte(),
                (address shr 16).toByte(),
                (address shr 8).toByte(),
                address.toByte(),
            ) + payload + byteArrayOf(0, 0x58, 0x52)

    @Test
    fun photoStreamHeaderAnnouncesImageSize() {
        // Real CY 03 start packet: 52-58-00-07-97-00-00-27-28-02-E8-58-52 = 10,024-byte image.
        val start = byteArrayOf(
            0x52, 0x58, 0, 7, 0x97.toByte(), 0, 0, 0x27, 0x28, 2, 0xE8.toByte(), 0x58, 0x52,
        )
        val assembler = EyevuePhotoAssembler()
        assertEquals(null, assembler.append(start))
        assertEquals(10024, assembler.declaredImageBytes)
    }

    @Test
    fun photoStreamWithoutHeaderAssemblesAndEndsOnJpegEoi() {
        val assembler = EyevuePhotoAssembler()
        // Two 2026-11-30 field streams began with a 0x98 chunk at address 0 and no 0x97 header.
        assertEquals(null, assembler.append(photoChunk(0, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2))))
        assertEquals(null, assembler.append(photoChunk(496, byteArrayOf(3, 4, 5, 6))))
        // The last chunk ends with the JPEG EOI marker, so the image completes without a 0x99 packet.
        val image = assembler.append(photoChunk(992, byteArrayOf(0xFF.toByte(), 0xD9.toByte(), 0, 0)))
        assertContentEquals(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 5, 6, 0xFF.toByte(), 0xD9.toByte()),
            image,
        )
        // A chunk whose address is not 0 cannot open a stream on its own.
        assertEquals(null, assembler.append(photoChunk(496, byteArrayOf(9, 9))))
    }

    @Test
    fun photoOverflowAndCancelledStreamsRequireFreshStart() {
        val assembler = EyevuePhotoAssembler(maxImageBytes = 4)
        val start = photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START)
        val first = photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, byteArrayOf(0, 0, 0, 0, 1, 2, 3))
        val second = photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, byteArrayOf(0, 0, 3, 0, 4, 5, 6))
        val end = photoPacket(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END)
        // A headerless first chunk at address 0 opens the image by itself.
        assertEquals(null, assembler.append(first))
        assertContentEquals(byteArrayOf(1, 2, 3), assembler.append(end))
        // A chunk whose address is not 0 cannot open a stream.
        assertEquals(null, assembler.append(second))
        assertEquals(null, assembler.append(end))
        assembler.append(start)
        assembler.append(first)
        assembler.append(second) // Overflow drops the entire image.
        assertEquals(null, assembler.append(end))
        assembler.append(start)
        assembler.append(first)
        assembler.reset()
        assertEquals(null, assembler.append(end))
        assembler.append(start)
        assembler.append(first)
        assertContentEquals(byteArrayOf(1, 2, 3), assembler.append(end))
    }
}
