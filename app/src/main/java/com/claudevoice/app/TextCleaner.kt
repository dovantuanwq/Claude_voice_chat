package com.claudevoice.app

/** Turns Claude's markdown-ish screen text into something pleasant to read aloud. */
object TextCleaner {
    private val fence = Regex("```[\\s\\S]*?(```|$)")
    private val inlineCode = Regex("`([^`]*)`")
    private val url = Regex("https?://\\S+")
    private val markup = Regex("[*#>~|]+")
    private val spaces = Regex("\\s+")
    private const val CODE_SYMBOLS = "{}();=<>[]/\\_|$&*"

    /** Heuristic: does this screen text chunk look like source code / terminal output? */
    fun looksLikeCode(s: String): Boolean {
        if (s.length < 20) return false
        val sym = s.count { it in CODE_SYMBOLS }
        if (sym.toDouble() / s.length > 0.08) return true
        val indented = s.lines().count { it.startsWith("    ") || it.startsWith("\t") }
        return indented >= 2
    }

    fun forSpeech(s: String, skipCode: Boolean, lang: String): String {
        var t = if (skipCode) s.replace(fence, " ") else s.replace("```", " ")
        val link = if (lang.startsWith("vi")) " liên kết " else " link "
        t = t.replace(url, link)
        t = t.replace(inlineCode, "\$1")
        t = t.replace(markup, " ")
        return t.replace(spaces, " ").trim()
    }

    /** Index just after the last sentence end in [s] (0 if none). Used while text is still streaming. */
    fun lastSentenceEnd(s: String): Int {
        for (i in s.length - 2 downTo 0) {
            val ch = s[i]
            if ((ch == '.' || ch == '!' || ch == '?' || ch == '…' || ch == ':' || ch == '\n') &&
                s[i + 1].isWhitespace()
            ) return i + 1
        }
        return 0
    }

    /** Split long text into pieces the TTS engine accepts. */
    fun split(s: String, max: Int = 3000): List<String> {
        if (s.length <= max) return listOf(s)
        val out = ArrayList<String>()
        var rest = s
        while (rest.length > max) {
            var cut = rest.lastIndexOf(' ', max)
            if (cut <= 0) cut = max
            out.add(rest.substring(0, cut))
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }
}
