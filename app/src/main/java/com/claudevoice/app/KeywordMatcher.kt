package com.claudevoice.app

import java.text.Normalizer

/**
 * Wake phrases for hands-free mode: "Claude ơi … OK Claude". Matching ignores case, Vietnamese
 * diacritics and punctuation, because speech recognisers spell "Claude" many ways.
 */
object KeywordMatcher {

    const val DEFAULT_START = "claude ơi, cloud ơi, clo ơi, clau ơi, claud ơi, clot ơi, cờ lốt ơi, cờ lao ơi"
    const val DEFAULT_END = "ok claude, ok cloud, okay claude, okay cloud, ok clo, ok clau, oke claude, oke cloud, ô kê claude, ô kê cloud"

    data class Hit(val start: Int, val end: Int)

    /** Result of feeding one recognised utterance. [send] is the finished message, if any. */
    data class Step(val collecting: Boolean, val buffer: String, val send: String?)

    fun parseList(csv: String): List<String> =
        csv.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Lowercase without diacritics, same length as [s] so indices map back to the original. */
    fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val c = ch.lowercaseChar()
            if (c == 'đ') {
                sb.append('d'); continue
            }
            val base = Normalizer.normalize(c.toString(), Normalizer.Form.NFD)
                .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
            sb.append(if (base.length == 1) base[0] else c)
        }
        return sb.toString()
    }

    private val regexCache = HashMap<String, Regex>()

    private fun phraseRegex(phrase: String): Regex = regexCache.getOrPut(phrase) {
        val words = normalize(phrase).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        Regex("(?<![\\p{L}\\p{N}])" + words.joinToString("[^\\p{L}\\p{N}]+") { Regex.escape(it) } + "(?![\\p{L}\\p{N}])")
    }

    /** Earliest occurrence of any phrase (longest wins on ties). */
    fun find(text: String, phrases: List<String>): Hit? {
        val norm = normalize(text)
        var best: Hit? = null
        for (p in phrases) {
            if (p.isBlank()) continue
            val m = phraseRegex(p).find(norm) ?: continue
            val h = Hit(m.range.first, m.range.last + 1)
            if (best == null || h.start < best.start || (h.start == best.start && h.end > best.end)) best = h
        }
        return best
    }

    private fun tidy(s: String): String = s.trim().trim(',', '.', '!', '?', ':', ';', '-', ' ').trim()

    private fun join(a: String, b: String): String = listOf(a, tidy(b)).filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * Feeds one utterance. Not collecting: wait for a start phrase. Collecting: append until an
     * end phrase, then return the text in between. A new start phrase restarts the message.
     */
    fun step(collecting: Boolean, buffer: String, heard: String, starts: List<String>, ends: List<String>): Step {
        var c = collecting
        var buf = buffer
        var rest = heard
        // The last start phrase wins: "Claude ơi … Claude ơi X" restarts with X.
        while (true) {
            val s = find(rest, starts) ?: break
            val e = if (c) find(rest, ends) else null
            if (e != null && e.start < s.start) break // end comes first: finish before the new start
            c = true
            buf = ""
            rest = rest.substring(s.end)
        }
        if (!c) return Step(false, "", null)
        val e = find(rest, ends) ?: return Step(true, join(buf, rest), null)
        val msg = tidy(join(buf, rest.substring(0, e.start)))
        return Step(false, "", msg.ifEmpty { null })
    }

    /** Push-to-talk: drop the phrases if the user says them anyway. */
    fun strip(text: String, starts: List<String>, ends: List<String>): String {
        var t = text
        find(t, starts)?.let { t = t.substring(it.end) }
        find(t, ends)?.let { t = t.substring(0, it.start) }
        return tidy(t)
    }
}
