package com.claudevoice.app

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory log the user can copy from the app to report problems. */
object Logbook {
    private const val MAX = 300
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun add(msg: String) {
        Log.d("ClaudeVoice", msg)
        lines.addLast("${fmt.format(Date())} $msg")
        while (lines.size > MAX) lines.removeFirst()
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")
}
