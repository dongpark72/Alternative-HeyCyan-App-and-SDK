package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.GeminiLiveDirect
import com.fersaiyan.cyanbridge.shared.prefs.remove
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.prefs.store
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The user's own Gemini API key for a direct Google Live connection.
 *
 * With a key saved here the app skips the CyanBridge account, the login check and the relay
 * entirely: [DefaultGeminiLiveTokenProvider] returns a `direct` token config pointing at Google's
 * BidiGenerateContent endpoint, so the free proxy's 25 minutes a day never apply.
 *
 * The key lives only in [GeminiLiveDirect], an encrypted SharedPreferences file on this phone. It is
 * never written to source, a plain preference, a log line or a backup, and nothing here prints it.
 */
object GeminiLiveDirectPrefs {
    /**
     * The default model for a direct session. Verified against Google's model catalogue: the Gemini
     * Developer API serves it for `bidiGenerateContent` on the v1beta endpoint (free tier included).
     * The relay's proxy runs the same model, so the client-built setup is the one already proven
     * against it.
     */
    const val DEFAULT_MODEL = "models/gemini-3.1-flash-live-preview"

    /** Google's documented raw-WebSocket endpoint; the API key travels as its `key` query parameter. */
    private const val ENDPOINT =
        "https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    /** One decrypted read of the saved key and model, so a caller never opens the store twice. */
    data class Snapshot(val apiKey: String, val model: String) {
        val isConfigured: Boolean get() = apiKey.isNotBlank()
        /** Masked form (`AIza…f3d9`) for the settings screen; never the whole key. */
        val hint: String get() = GeminiLiveDirectPrefs.maskKey(apiKey)
        /** The model this snapshot would connect with, as `models/{id}`. */
        val resolvedModel: String get() = GeminiLiveDirectPrefs.normalizeModel(model)
    }

    fun snapshot(context: Context): Snapshot {
        val store = GeminiLiveDirect.store(context)
        return Snapshot(
            apiKey = GeminiLiveDirect.apiKey.read(store).trim(),
            model = GeminiLiveDirect.model.read(store).trim(),
        )
    }

    fun isConfigured(context: Context): Boolean = snapshot(context).isConfigured

    fun setApiKey(context: Context, key: String) {
        val trimmed = key.trim()
        if (trimmed.isBlank()) GeminiLiveDirect.apiKey.remove(context) else GeminiLiveDirect.apiKey[context] = trimmed
    }

    /** A masked label for the settings screen (`AIza…f3d9`); never the whole key. */
    fun maskedHint(context: Context): String = snapshot(context).hint

    fun maskKey(key: String): String {
        val trimmed = key.trim()
        if (trimmed.length <= 8) return "••••"
        return trimmed.take(4) + "…" + trimmed.takeLast(4)
    }

    /** The saved model override as `models/{id}`; [DEFAULT_MODEL] when the user left it blank. */
    fun model(context: Context): String = snapshot(context).resolvedModel

    fun setModel(context: Context, model: String) {
        val normalized = normalizeModel(model)
        if (normalized == DEFAULT_MODEL) {
            GeminiLiveDirect.model.remove(context)
        } else {
            GeminiLiveDirect.model[context] = normalized
        }
    }

    fun clear(context: Context) {
        GeminiLiveDirect.apiKey.remove(context)
        GeminiLiveDirect.model.remove(context)
    }

    /** Accepts `gemini-3.8-live`, `models/gemini-3.8-live` or a blank value alike. */
    fun normalizeModel(raw: String): String {
        val id = raw.trim().removePrefix("models/").trim()
        return if (id.isBlank()) DEFAULT_MODEL else "models/$id"
    }

    /** The saved override exactly as stored (blank means default), for the settings text field. */
    fun storedModel(context: Context): String = snapshot(context).model

    /**
     * The direct WebSocket URL with the key as Google documents it. The URL builder encodes the
     * key, so a key with unusual characters still yields a valid request.
     */
    fun websocketUrl(apiKey: String): String =
        ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey.trim())
            .build()
            .toString()
            .replaceFirst("https://", "wss://")

    /** The URL without its query, the only part safe to log. */
    fun safeEndpointLabel(websocketUrl: String): String = websocketUrl.substringBefore("?")
}
