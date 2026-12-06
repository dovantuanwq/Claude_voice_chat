package com.claudevoice.app

/**
 * Decides which parts of Claude's (still streaming) reply are new and should be read aloud.
 *
 * The screen text is rebuilt from several views on every scan, so it does not always grow at
 * the end (a list item or paragraph earlier in the reply can still change). Remembering
 * "how many characters were read" then skips text; instead we remember *which sentences*
 * were read.
 */
class ReplyReader {
    private val spoken = ArrayList<String>()

    fun reset() = spoken.clear()

    /** New text to read. While streaming ([final] false) the last, maybe unfinished, sentence waits. */
    fun next(full: String, final: Boolean): String {
        val units = units(full)
        val ready = if (final || full.endsWith("\n")) units else units.dropLast(1)
        val out = StringBuilder()
        for (u in ready) {
            val key = norm(u)
            if (key.isEmpty() || spoken.contains(key)) continue
            // A sentence that was read before and has grown since: read only the new words.
            val prev = spoken.filter { it.length >= 4 && key.startsWith(it) }.maxByOrNull { it.length }
            spoken.add(key)
            val piece = if (prev != null) u.trim().drop(prev.length).trim() else u.trim()
            if (piece.isNotEmpty()) out.append(piece).append('\n')
        }
        return out.toString().trim()
    }

    companion object {
        private val ws = Regex("\\s+")
        private fun norm(s: String) = s.replace(ws, " ").trim()

        /** Lines, and sentences inside lines. Each keeps its punctuation. */
        fun units(full: String): List<String> {
            val out = ArrayList<String>()
            for (line in full.split('\n')) {
                var start = 0
                for (i in line.indices) {
                    val c = line[i]
                    if ((c == '.' || c == '!' || c == '?' || c == '…') &&
                        (i + 1 == line.length || line[i + 1].isWhitespace()) &&
                        !isListNumber(line, start, i)
                    ) {
                        out.add(line.substring(start, i + 1)); start = i + 1
                    }
                }
                out.add(line.substring(start))
            }
            return out.filter { it.isNotBlank() }
        }

        /** "4." at the start of a list item is not a sentence end. */
        private fun isListNumber(line: String, start: Int, dot: Int): Boolean {
            val seg = line.substring(start, dot).trim()
            return seg.isNotEmpty() && seg.length <= 3 && seg.all { it.isDigit() || it.isLetter() && seg.length == 1 }
        }
    }
}
