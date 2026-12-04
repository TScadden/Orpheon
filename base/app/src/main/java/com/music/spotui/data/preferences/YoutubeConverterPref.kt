package com.music.spotui.data.preferences

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.spotui.data.api.YoutubeConverterConfig

/**
 * The user's own YouTube converter service (Settings → Sources → YouTube
 * converter): its address and the key it answers to. Both blank — the
 * default — means no converter: YouTube imports get their audio the built-in
 * way (the ladder, then the video's own player). With both filled in, an
 * import asks the converter first and falls back to the built-in way on any
 * failure (see YoutubeConverter). Read as state by both looks' Settings;
 * read from storage by the import, so a value typed moments ago counts.
 */
object YoutubeConverterPref {
    private const val PREFS = "youtube_converter_pref"
    private const val KEY_BASE = "converter_base"
    private const val KEY_KEY = "converter_key"

    var baseUrl by mutableStateOf(
        runCatching { prefs(com.music.spotui.di.Graph.app).getString(KEY_BASE, "") }.getOrNull().orEmpty())
        private set
    var key by mutableStateOf(
        runCatching { prefs(com.music.spotui.di.Graph.app).getString(KEY_KEY, "") }.getOrNull().orEmpty())
        private set

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The stored address, exactly as typed (the import trims it when it builds the config). */
    fun base(c: Context): String = prefs(c).getString(KEY_BASE, "").orEmpty()

    /** The stored key, exactly as typed. */
    fun key(c: Context): String = prefs(c).getString(KEY_KEY, "").orEmpty()

    fun setBase(c: Context, value: String) {
        baseUrl = value
        prefs(c).edit().putString(KEY_BASE, value).apply()
    }

    fun setKey(c: Context, value: String) {
        key = value
        prefs(c).edit().putString(KEY_KEY, value).apply()
    }

    /**
     * The converter an import asks, or null when the converter is off: either
     * field blank. The address is trimmed of spaces and any trailing slash,
     * so "http://host:port/" and "http://host:port" are the same converter.
     */
    fun config(c: Context): YoutubeConverterConfig? {
        val base = base(c).trim().trimEnd('/')
        val k = key(c).trim()
        return if (base.isEmpty() || k.isEmpty()) null else YoutubeConverterConfig(base, k)
    }
}
