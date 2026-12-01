package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * Function tools Gemini Live may call. The relay declares them in the setup it constrains into the
 * session (website `lib/gemini-live.ts` GEMINI_LIVE_TOOL_DECLARATIONS); the app only names the ones
 * it handles. [declarations] mirrors the relay for setups the client builds itself (no relay setup),
 * which is every `direct` session.
 */
internal object GeminiLiveTools {
    const val END_SESSION = "end_session"
    const val PHONE_TASK = "phone_task"
    const val PHONE_TASK_ARG = "task"

    // On-glasses buttons: the same BLE frames the dashboard controls write, so the photo/video/audio
    // file stays on the glasses and only the AI-photo button streams an image to Gemini.
    const val TAKE_PHOTO = "take_photo"
    const val START_VIDEO = "start_video"
    const val STOP_VIDEO = "stop_video"
    const val START_AUDIO = "start_audio"
    const val STOP_AUDIO = "stop_audio"

    // AI-photo shutter: the image streams back to the phone and into the running conversation, so the
    // model can answer "what is this?". Unlike the tools above, nothing is saved on the glasses.
    const val LOOK_AT_VIEW = "look_at_view"

    // Phone-side audio transport: volume of the active stream and media keys, which the paired
    // glasses/handsfree receive as their own A2DP volume and buttons.
    const val VOLUME_UP = "volume_up"
    const val VOLUME_DOWN = "volume_down"
    const val MEDIA_NEXT = "media_next"
    const val MEDIA_PREVIOUS = "media_previous"
    const val MEDIA_PLAY_PAUSE = "media_play_pause"

    /** Query parameter / body field carrying the requested tool names. */
    const val REQUEST_FIELD = "tools"

    /**
     * Tools the CyanBridge relay declares in its own setup. A name outside this set exists only in a
     * setup the client builds (a `direct` session with the user's own key), so it is never sent to the
     * relay, which must not be asked to declare a tool it does not know.
     */
    val RELAY_TOOLS: Set<String> = setOf(END_SESSION, PHONE_TASK)

    /**
     * No-argument controls, in declaration order, with the description Gemini reads when deciding to
     * call one. Each says what the user may say (Korean and English) and what the tool does not do.
     */
    private val CONTROL_DESCRIPTIONS: Map<String, String> = linkedMapOf(
        TAKE_PHOTO to
            "Take a photo with the camera of the user's smart glasses and keep it on the glasses. " +
            "Call it when the user asks to take a photo, picture or shot with the glasses, in any language " +
            "(for example \"사진 찍어줘\", \"사진 한 장 찍어\", \"take a picture\"). The photo is not sent to you, " +
            "so never describe what it shows; confirm in a few words after the call.",
        START_VIDEO to
            "Start recording a video on the user's smart glasses. Call it when the user asks to start recording " +
            "or rolling a video with the glasses (for example \"동영상 찍어줘\", \"영상 녹화 시작해\", " +
            "\"start recording a video\"). The glasses keep recording until stop_video is called; confirm briefly.",
        STOP_VIDEO to
            "Stop the video recording that is running on the user's smart glasses. Call it when the user asks to " +
            "stop recording or stop the video (for example \"그만 찍어\", \"녹화 중지해\", \"stop recording\").",
        START_AUDIO to
            "Start an audio-only recording on the user's smart glasses. Call it when the user asks to record just " +
            "the sound, or a voice memo, with the glasses (for example \"소리만 녹음해줘\", \"음성 녹음 시작해\", " +
            "\"record audio\"). It is not this conversation and not a video.",
        STOP_AUDIO to
            "Stop the audio-only recording that is running on the user's smart glasses. Call it when the user asks " +
            "to stop the recording or the voice memo (for example \"녹음 그만\", \"녹음 중지\", \"stop recording audio\").",
        LOOK_AT_VIEW to
            "Look through the user's smart glasses: takes a fresh photo with the glasses camera and puts it in " +
            "this conversation, so you can answer what the user is asking about what they see. Call it when the " +
            "user asks what something is, asks you to look, read or identify something, or asks about what is in " +
            "front of them (for example \"이게 뭐야?\", \"내 앞에 뭐가 있어?\", \"이거 읽어줘\", \"what is this?\", " +
            "\"look at this\"). After the call, describe or answer from the new photo in one or two short sentences.",
        VOLUME_UP to
            "Turn the media volume of the phone, and of the Bluetooth headset or glasses it plays through, up one " +
            "step. Call it when the user asks for the sound to be louder (for example \"볼륨 올려줘\", \"소리 키워\", " +
            "\"turn it up\").",
        VOLUME_DOWN to
            "Turn the media volume of the phone, and of the Bluetooth headset or glasses it plays through, down one " +
            "step. Call it when the user asks for the sound to be quieter (for example \"볼륨 내려줘\", \"소리 줄여\", " +
            "\"turn it down\").",
        MEDIA_NEXT to
            "Skip to the next track of whatever music or podcast is playing on the phone or the Bluetooth device it " +
            "plays through. Call it when the user asks for the next song (for example \"다음 곡\", \"다음 노래\", " +
            "\"next track\").",
        MEDIA_PREVIOUS to
            "Go back to the previous track of whatever music or podcast is playing on the phone or the Bluetooth " +
            "device it plays through. Call it when the user asks for the previous song (for example \"이전 곡\", " +
            "\"previous track\").",
        MEDIA_PLAY_PAUSE to
            "Play or pause the music or podcast on the phone or the Bluetooth device it plays through. Call it when " +
            "the user asks to play, pause, resume or stop the music (for example \"음악 틀어줘\", \"재생해\", " +
            "\"일시정지\", \"pause the music\").",
    )

    fun declarations(names: List<String>): JSONArray? {
        val functions = JSONArray()
        if (END_SESSION in names) functions.put(
            JSONObject()
                .put("name", END_SESSION)
                .put(
                    "description",
                    "End this Live conversation. Call it only when the user clearly asks to stop or end the conversation, " +
                        "or says goodbye to end it. Never call it for questions that only mention stopping or arriving. " +
                        "Say a short goodbye before calling it.",
                ),
        )
        if (PHONE_TASK in names) functions.put(
            JSONObject()
                .put("name", PHONE_TASK)
                .put(
                    "description",
                    "Ask the user's phone agent to operate the phone or an app for them (open an app, play music, send a message, " +
                        "set an alarm). Use it only when the user asks you to do something on their phone, not for questions about " +
                        "how to do it. The agent asks the user to confirm calls, messages, email and alarms.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                PHONE_TASK_ARG,
                                JSONObject().put("type", "STRING").put("description", "The task in the user's words, complete enough to act on."),
                            ),
                        )
                        .put("required", JSONArray().put(PHONE_TASK_ARG)),
                ),
        )
        for ((name, description) in CONTROL_DESCRIPTIONS) {
            if (name in names) functions.put(JSONObject().put("name", name).put("description", description))
        }
        return if (functions.length() == 0) null else JSONArray().put(JSONObject().put("functionDeclarations", functions))
    }
}
