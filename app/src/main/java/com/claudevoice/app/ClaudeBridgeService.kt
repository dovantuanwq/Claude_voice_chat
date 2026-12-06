package com.claudevoice.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility service that operates the official Claude app (works in both Chat and Code):
 * types the recognised text into the input box, taps Send, then watches the screen and
 * reports the reply text as it streams in.
 */
class ClaudeBridgeService : AccessibilityService() {

    interface Listener {
        fun onResponseUpdate(text: String)
        fun onResponseDone(text: String)
        fun onBridgeError(message: String)
    }

    companion object {
        const val CLAUDE_PKG = "com.anthropic.claude"

        @Volatile
        var instance: ClaudeBridgeService? = null
            private set

        private const val TICK_MS = 400L
        private const val STABLE_AFTER_STOP_MS = 1200L
        private const val STABLE_NO_STOP_MS = 3500L
        private const val TIMEOUT_MS = 5 * 60 * 1000L
        private const val NO_REPLY_MS = 60 * 1000L

        /** Transient UI labels that are never part of the reply. */
        private val IGNORE = Regex(
            "(?i)^(thinking|đang suy nghĩ|claude is thinking|copy|sao chép|retry|thử lại|edit|chỉnh sửa|" +
                "\\d{1,2}:\\d{2}( ?[ap]m)?|claude can make mistakes.*|claude có thể mắc lỗi.*)$"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tracker: Tracker? = null

    private class Tracker(
        val sent: String,
        val baseline: Set<String>,
        val listener: Listener,
    ) {
        val chunks = ArrayList<String>()
        var lastText = ""
        var lastChange = SystemClock.uptimeMillis()
        var sawGenerating = false
        val start = SystemClock.uptimeMillis()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Polling in tick() is more reliable than events (they are throttled), so nothing here.
    }

    override fun onInterrupt() {}

    // ---------------------------------------------------------------- public API

    fun isClaudeOnScreen(): Boolean = claudeRoot() != null

    fun isTracking(): Boolean = tracker != null

    /** Types [text] into Claude's input box, taps Send and starts tracking the reply. */
    fun sendMessage(text: String, listener: Listener) {
        Logbook.add("bridge send: $text")
        cancelTracking(clickStop = false)
        val root = claudeRoot() ?: return listener.onBridgeError("Hãy mở app Claude trước")
        val input = findInput(root) ?: return listener.onBridgeError("Không tìm thấy ô nhập tin nhắn")
        val baseline = collectTexts(root).map { it.trim() }.toHashSet()

        input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return listener.onBridgeError("Không điền được chữ vào ô nhập")
        }

        val attempt = ++sendAttempt
        trySend(attempt, text, baseline, listener, triesLeft = 12)
    }

    private var sendAttempt = 0

    /**
     * Taps Send once it is enabled (the app enables it a moment after the text appears; node info
     * can lag behind), then checks the message really left the input box before tracking the reply.
     */
    private fun trySend(attempt: Int, text: String, baseline: Set<String>, listener: Listener, triesLeft: Int) {
        handler.postDelayed({
            if (attempt != sendAttempt) return@postDelayed
            val r = claudeRoot() ?: return@postDelayed listener.onBridgeError("Mất kết nối với app Claude")
            val send = findButton(r, Prefs.safeRegex(Prefs.sendRegex(this), Prefs.DEFAULT_SEND_REGEX), descOnly = false)
            if (send == null && triesLeft > 0) {
                trySend(attempt, text, baseline, listener, triesLeft - 1)
                return@postDelayed
            }
            var how = "button ${send?.contentDescription ?: send?.text}"
            var ok = send?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!ok && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                how = "ime-enter"
                ok = findInput(r)?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
            }
            Logbook.add("bridge send via $how ok=$ok")
            if (!ok) {
                listener.onBridgeError("Không tìm thấy nút Gửi. Xem mục Nâng cao trong app.")
                return@postDelayed
            }
            verifySent(attempt, text, baseline, listener)
        }, 200)
    }

    private fun verifySent(attempt: Int, text: String, baseline: Set<String>, listener: Listener) {
        handler.postDelayed({
            if (attempt != sendAttempt) return@postDelayed
            val r = claudeRoot()
            val stillThere = r?.let { findInput(it)?.text?.toString()?.trim() } == text.trim()
            if (stillThere) {
                Logbook.add("bridge send: text still in input box")
                listener.onBridgeError("Chưa gửi được tin nhắn. Xem mục Nâng cao trong app.")
                return@postDelayed
            }
            tracker = Tracker(text.trim(), baseline, listener)
            handler.postDelayed(tickRunnable, TICK_MS)
        }, 800)
    }

    /** Stops following the current reply; optionally taps Claude's Stop button to save usage. */
    fun cancelTracking(clickStop: Boolean) {
        sendAttempt++
        val had = tracker != null
        tracker = null
        handler.removeCallbacks(tickRunnable)
        if (had && clickStop) {
            claudeRoot()?.let { root ->
                findButton(root, Prefs.safeRegex(Prefs.stopRegex(this), Prefs.DEFAULT_STOP_REGEX), descOnly = true)
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
    }

    /** Text dump of Claude's current screen structure, for tuning the detection rules. */
    fun dumpTree(): String {
        val root = claudeRoot() ?: return "(Không thấy app Claude trên màn hình)"
        val sb = StringBuilder()
        val b = Rect()
        walk(root) { n, depth ->
            if (sb.length > 30000) return@walk
            n.getBoundsInScreen(b)
            sb.append("  ".repeat(depth.coerceAtMost(30)))
                .append(n.className?.toString()?.substringAfterLast('.') ?: "?")
            n.viewIdResourceName?.let { sb.append(" id=").append(it.substringAfter(":id/")) }
            n.text?.let { sb.append(" text=\"").append(it.toString().take(80).replace("\n", "⏎")).append('"') }
            n.contentDescription?.let { sb.append(" desc=\"").append(it.toString().take(80)).append('"') }
            if (n.isEditable) sb.append(" [E]")
            if (n.isClickable) sb.append(" [C]")
            if (!n.isEnabled) sb.append(" [off]")
            sb.append(' ').append(b.toShortString()).append('\n')
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- tracking

    private val tickRunnable = object : Runnable {
        override fun run() {
            val t = tracker ?: return
            scan(t)
            if (tracker === t) handler.postDelayed(this, TICK_MS)
        }
    }

    private fun scan(t: Tracker) {
        val now = SystemClock.uptimeMillis()
        val root = claudeRoot()
        if (root != null) {
            val generating = findButton(
                root, Prefs.safeRegex(Prefs.stopRegex(this), Prefs.DEFAULT_STOP_REGEX), descOnly = true
            ) != null
            if (generating) t.sawGenerating = true

            for (raw in collectTexts(root)) {
                val x = raw.trim()
                if (x.length < 2 || x in t.baseline || IGNORE.matches(x) || isEcho(x, t.sent)) continue
                merge(t.chunks, x)
            }

            val skipCode = Prefs.skipCode(this)
            val full = t.chunks
                .filter { !(skipCode && TextCleaner.looksLikeCode(it)) }
                .joinToString("\n")

            if (full != t.lastText) {
                t.lastText = full
                t.lastChange = now
                t.listener.onResponseUpdate(full)
            }
            val stableFor = now - t.lastChange
            val need = if (t.sawGenerating) STABLE_AFTER_STOP_MS else STABLE_NO_STOP_MS
            if (full.isNotEmpty() && !generating && stableFor >= need) {
                finish(t, full)
                return
            }
        }
        if (t.lastText.isEmpty() && !t.sawGenerating && now - t.start > NO_REPLY_MS) {
            Logbook.add("bridge: no reply after ${NO_REPLY_MS / 1000}s")
            tracker = null
            handler.removeCallbacks(tickRunnable)
            t.listener.onBridgeError("Claude chưa trả lời. Thử lại.")
            return
        }
        if (now - t.start > TIMEOUT_MS) finish(t, t.lastText)
    }

    private fun finish(t: Tracker, text: String) {
        Logbook.add("bridge done (sawStop=${t.sawGenerating}): ${text.take(120)}")
        tracker = null
        handler.removeCallbacks(tickRunnable)
        t.listener.onResponseDone(text)
    }

    private fun isEcho(x: String, sent: String): Boolean {
        val a = x.replace(Regex("\\s+"), " ")
        val b = sent.replace(Regex("\\s+"), " ")
        return a == b || (a.length >= 10 && b.startsWith(a))
    }

    /** Adds [x] to [chunks]; a chunk that grew while streaming replaces its older, shorter version. */
    private fun merge(chunks: MutableList<String>, x: String) {
        for (i in chunks.indices) {
            val c = chunks[i]
            if (x == c || c.contains(x)) return
            if (x.startsWith(c)) {
                chunks[i] = x
                return
            }
        }
        chunks.add(x)
    }

    // ---------------------------------------------------------------- node helpers

    private fun claudeRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { if (it.packageName == CLAUDE_PKG) return it }
        try {
            for (w in windows) {
                val r = w.root ?: continue
                if (r.packageName == CLAUDE_PKG) return r
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int = 0, f: (AccessibilityNodeInfo, Int) -> Unit) {
        if (n == null || depth > 80) return
        f(n, depth)
        for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, f)
    }

    /** The bottom-most editable field: Claude's message box. */
    private fun findInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestBottom = -1
        val b = Rect()
        walk(root) { n, _ ->
            if (n.isEditable && n.isVisibleToUser) {
                n.getBoundsInScreen(b)
                if (b.bottom > bestBottom) {
                    bestBottom = b.bottom
                    best = n
                }
            }
        }
        return best
    }

    /** A clickable, enabled control whose label matches [re]; the bottom-most match wins. */
    private fun findButton(root: AccessibilityNodeInfo, re: Regex, descOnly: Boolean): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestBottom = -1
        val b = Rect()
        walk(root) { n, _ ->
            if (n.isEditable || !n.isVisibleToUser) return@walk
            val desc = n.contentDescription?.toString().orEmpty()
            val isButtonClass = n.className?.toString()?.contains("Button") == true
            val label = if (desc.isNotEmpty()) desc else if (!descOnly && isButtonClass) n.text?.toString().orEmpty() else ""
            if (label.isEmpty() || label.length > 40 || !re.containsMatchIn(label)) return@walk
            val target = clickableSelfOrParent(n) ?: return@walk
            if (!target.isEnabled) return@walk
            target.getBoundsInScreen(b)
            if (b.bottom > bestBottom) {
                bestBottom = b.bottom
                best = target
            }
        }
        return best
    }

    private fun clickableSelfOrParent(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = n
        repeat(4) {
            val c = cur ?: return null
            if (c.isClickable) return c
            cur = c.parent
        }
        return null
    }

    /** Visible, non-editable, non-button text on screen, in layout order. */
    private fun collectTexts(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        walk(root) { n, _ ->
            val txt = n.text ?: return@walk
            if (n.isEditable) return@walk
            val cls = n.className?.toString().orEmpty()
            if (cls.contains("Button") || cls.contains("EditText")) return@walk
            val s = txt.toString()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }
}
