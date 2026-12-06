package com.claudevoice.app

import android.content.Context
import android.content.SharedPreferences

/** All user settings, stored in SharedPreferences. */
object Prefs {
    const val MODE_PUSH = "push"
    const val MODE_CONTINUOUS = "continuous"

    const val DEFAULT_SEND_REGEX = "(?i)(send|gửi|submit)"
    const val DEFAULT_STOP_REGEX = "(?i)(stop|dừng)"

    private fun sp(c: Context): SharedPreferences =
        c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun mode(c: Context): String = sp(c).getString("mode", MODE_PUSH) ?: MODE_PUSH
    fun setMode(c: Context, v: String) = sp(c).edit().putString("mode", v).apply()

    /** Pause (ms) that ends a sentence. Lower = sends sooner, higher = tolerates hesitation. */
    fun silenceMs(c: Context): Int = sp(c).getInt("silenceMs", 1500)
    fun setSilenceMs(c: Context, v: Int) = sp(c).edit().putInt("silenceMs", v).apply()

    /** Delay (ms) between recognising speech and sending it; a tap cancels meanwhile. */
    fun sendDelayMs(c: Context): Int = sp(c).getInt("sendDelayMs", 1000)
    fun setSendDelayMs(c: Context, v: Int) = sp(c).edit().putInt("sendDelayMs", v).apply()

    /** Hands-free mode only sends "Claude ơi … OK Claude". */
    fun wakeWords(c: Context): Boolean = sp(c).getBoolean("wakeWords2", false)
    fun setWakeWords(c: Context, v: Boolean) = sp(c).edit().putBoolean("wakeWords2", v).apply()

    fun wakeStart(c: Context): String =
        sp(c).getString("wakeStart", null)?.takeIf { it.isNotBlank() } ?: KeywordMatcher.DEFAULT_START
    fun setWakeStart(c: Context, v: String) = sp(c).edit().putString("wakeStart", v).apply()

    fun wakeEnd(c: Context): String =
        sp(c).getString("wakeEnd", null)?.takeIf { it.isNotBlank() } ?: KeywordMatcher.DEFAULT_END
    fun setWakeEnd(c: Context, v: String) = sp(c).edit().putString("wakeEnd", v).apply()

    /** Owner voiceprint (comma-separated floats), empty = not enrolled. */
    fun ownerVoice(c: Context): String = sp(c).getString("ownerVoice", "") ?: ""
    fun setOwnerVoice(c: Context, v: String) = sp(c).edit().putString("ownerVoice", v).apply()

    /** Hands-free mode reacts only to the enrolled voice. */
    fun ownerOnly(c: Context): Boolean = sp(c).getBoolean("ownerOnly", false)
    fun setOwnerOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("ownerOnly", v).apply()

    /** Minimum voiceprint similarity (0..1) to accept the owner. */
    fun ownerThreshold(c: Context): Float = sp(c).getFloat("ownerThreshold", 0.5f)
    fun setOwnerThreshold(c: Context, v: Float) = sp(c).edit().putFloat("ownerThreshold", v).apply()

    /** BCP-47 tag used for both speech recognition and TTS. */
    fun lang(c: Context): String = sp(c).getString("lang", "vi-VN") ?: "vi-VN"
    fun setLang(c: Context, v: String) = sp(c).edit().putString("lang", v).apply()

    fun speechRate(c: Context): Float = sp(c).getFloat("rate", 1.1f)
    fun setSpeechRate(c: Context, v: Float) = sp(c).edit().putFloat("rate", v).apply()

    fun autoRead(c: Context): Boolean = sp(c).getBoolean("autoRead", true)
    fun setAutoRead(c: Context, v: Boolean) = sp(c).edit().putBoolean("autoRead", v).apply()

    /** Skip code blocks when reading aloud (useful for Claude Code). */
    fun skipCode(c: Context): Boolean = sp(c).getBoolean("skipCode", true)
    fun setSkipCode(c: Context, v: Boolean) = sp(c).edit().putBoolean("skipCode", v).apply()

    fun sendRegex(c: Context): String =
        sp(c).getString("sendRegex", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SEND_REGEX
    fun setSendRegex(c: Context, v: String) = sp(c).edit().putString("sendRegex", v).apply()

    fun stopRegex(c: Context): String =
        sp(c).getString("stopRegex", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_STOP_REGEX
    fun setStopRegex(c: Context, v: String) = sp(c).edit().putString("stopRegex", v).apply()

    /** Recognition service that last worked ("" = system default). */
    fun recognizer(c: Context): String = sp(c).getString("recognizer", "") ?: ""
    fun setRecognizer(c: Context, v: String) = sp(c).edit().putString("recognizer", v).apply()

    fun lastDump(c: Context): String = sp(c).getString("lastDump", "") ?: ""
    fun setLastDump(c: Context, v: String) = sp(c).edit().putString("lastDump", v).apply()

    fun bubbleX(c: Context): Int = sp(c).getInt("bx", 24)
    fun bubbleY(c: Context): Int = sp(c).getInt("by", 400)
    fun setBubblePos(c: Context, x: Int, y: Int) = sp(c).edit().putInt("bx", x).putInt("by", y).apply()

    fun safeRegex(pattern: String, fallback: String): Regex =
        try { Regex(pattern) } catch (e: Exception) { Regex(fallback) }
}
