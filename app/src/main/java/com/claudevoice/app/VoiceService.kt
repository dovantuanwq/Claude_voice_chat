package com.claudevoice.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Foreground service hosting the floating bubble, speech recognition (free, on-device/Google)
 * and text-to-speech (free, Android TTS). Talks to the Claude app via [ClaudeBridgeService].
 *
 * Bubble gestures
 *  - Push-to-talk mode: hold to speak, release to send. Pressing while Claude talks interrupts it.
 *  - Continuous mode: tap to start the hands-free loop; tap while Claude talks to interrupt and
 *    speak; tap while listening or long-press to end the loop.
 *  - Drag to move.
 */
class VoiceService : Service(), RecognitionListener, TextToSpeech.OnInitListener,
    ClaudeBridgeService.Listener {

    enum class State { IDLE, LISTENING, WAITING, SPEAKING }

    companion object {
        const val ACTION_STOP = "com.claudevoice.app.STOP"
        const val ACTION_DUMP = "com.claudevoice.app.DUMP"
        private const val CHANNEL = "voice"
        private const val NOTIF_ID = 1

        @Volatile
        var running = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var overlay: LinearLayout
    private lateinit var bubble: TextView
    private lateinit var label: TextView
    private lateinit var params: WindowManager.LayoutParams

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var state = State.IDLE
    private var sessionActive = false // continuous mode loop running
    private var silentRetries = 0

    // Reading-aloud progress for the current reply.
    private var spokenLen = 0
    private var pendingUtterances = 0
    private var responseDone = true
    private var utteranceSeq = 0

    private val continuous get() = Prefs.mode(this) == Prefs.MODE_CONTINUOUS

    // ---------------------------------------------------------------- lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        startAsForeground()
        tts = TextToSpeech(this, this)
        createOverlay()
        setState(State.IDLE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_DUMP -> {
                val dump = ClaudeBridgeService.instance?.dumpTree() ?: "(Chưa bật dịch vụ Trợ năng)"
                Prefs.setLastDump(this, dump)
                Toast.makeText(this, "Đã chụp cấu trúc màn hình (${dump.length} ký tự)", Toast.LENGTH_SHORT).show()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        ClaudeBridgeService.instance?.cancelTracking(clickStop = false)
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        tts = null
        try {
            wm.removeView(overlay)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Claude Voice", NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_STOP), flags
        )
        val dumpPi = PendingIntent.getService(
            this, 2, Intent(this, VoiceService::class.java).setAction(ACTION_DUMP), flags
        )
        val openPi = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), flags)
        val notif = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Claude Voice đang chạy")
            .setContentText("Giữ hoặc chạm bong bóng để nói")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "Chụp UI", dumpPi).build())
            .addAction(Notification.Action.Builder(null, "Tắt", stopPi).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    // ---------------------------------------------------------------- overlay

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlay() {
        wm = getSystemService(WindowManager::class.java)
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        bubble = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            elevation = dp(6f).toFloat()
        }
        overlay.addView(bubble, LinearLayout.LayoutParams(dp(64f), dp(64f)))
        label = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxWidth = dp(220f)
            maxLines = 3
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat()
                setColor(0xCC222222.toInt())
            }
            visibility = View.GONE
        }
        overlay.addView(label, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4f) })

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Prefs.bubbleX(this@VoiceService)
            y = Prefs.bubbleY(this@VoiceService)
        }
        bubble.setOnTouchListener(BubbleTouch())
        wm.addView(overlay, params)
    }

    private inner class BubbleTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var pttStarted = false
        private var longPressed = false
        private val slop = dp(12f)

        private val longPress = Runnable {
            if (!moved && continuous) {
                longPressed = true
                endSession()
                toastLabel("Đã dừng hội thoại")
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    moved = false; pttStarted = false; longPressed = false
                    if (continuous) {
                        handler.postDelayed(longPress, 800)
                    } else {
                        interruptReply()
                        pttStarted = startListening()
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        handler.removeCallbacks(longPress)
                        if (pttStarted) {
                            cancelListening()
                            pttStarted = false
                        }
                    }
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        wm.updateViewLayout(overlay, params)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (moved) {
                        Prefs.setBubblePos(this@VoiceService, params.x, params.y)
                    } else if (!continuous) {
                        if (pttStarted && state == State.LISTENING) recognizer?.stopListening()
                    } else if (!longPressed && e.actionMasked == MotionEvent.ACTION_UP) {
                        onContinuousTap()
                    }
                }
            }
            return true
        }
    }

    private fun onContinuousTap() {
        when {
            !sessionActive -> {
                sessionActive = true
                startListening()
            }
            state == State.SPEAKING || state == State.WAITING -> {
                interruptReply()
                startListening()
            }
            else -> {
                endSession()
                toastLabel("Đã dừng hội thoại")
            }
        }
    }

    private fun setState(s: State) {
        state = s
        val (color, icon) = when (s) {
            State.IDLE -> (if (sessionActive) 0xFF3949AB.toInt() else 0xFF607D8B.toInt()) to "🎤"
            State.LISTENING -> 0xFFE53935.toInt() to "👂"
            State.WAITING -> 0xFFFB8C00.toInt() to "⏳"
            State.SPEAKING -> 0xFF43A047.toInt() to "🔊"
        }
        bubble.text = icon
        bubble.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(2f), Color.WHITE)
        }
        if (s != State.LISTENING) {
            bubble.scaleX = 1f; bubble.scaleY = 1f
        }
    }

    private fun showLabel(text: String) {
        label.text = text
        label.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private val hideLabel = Runnable { showLabel("") }

    private fun toastLabel(text: String, ms: Long = 3000) {
        showLabel(text)
        handler.removeCallbacks(hideLabel)
        handler.postDelayed(hideLabel, ms)
    }

    // ---------------------------------------------------------------- speech recognition

    /** @return true if listening actually started. */
    private fun startListening(): Boolean {
        handler.removeCallbacks(restartListening)
        handler.removeCallbacks(retryListening)
        if (ClaudeBridgeService.instance == null) {
            toastLabel("Chưa bật Trợ năng cho Claude Voice")
            sessionActive = false
            setState(State.IDLE)
            return false
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toastLabel("Máy không có dịch vụ nhận giọng nói (cài app Google)")
            sessionActive = false
            setState(State.IDLE)
            return false
        }
        tts?.stop()
        val rec = recognizer ?: createRecognizer().also {
            it.setRecognitionListener(this)
            recognizer = it
        }
        rec.cancel()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.lang(this@VoiceService))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (!continuous) {
                // Push-to-talk: let the user pause without being cut off.
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
            }
        }
        setState(State.LISTENING)
        showLabel("Đang nghe…")
        rec.startListening(intent)
        return true
    }

    private fun cancelListening() {
        recognizer?.cancel()
        showLabel("")
        setState(State.IDLE)
    }

    /** Retry with another recognizer, in either mode. */
    private val retryListening = Runnable {
        if (state == State.IDLE) startListening()
    }

    private val restartListening = Runnable {
        if (sessionActive && state == State.IDLE) startListening()
    }

    override fun onReadyForSpeech(p: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onBufferReceived(b: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(t: Int, p: Bundle?) {}

    override fun onRmsChanged(rms: Float) {
        if (state != State.LISTENING) return
        val s = 1f + rms.coerceIn(0f, 10f) / 40f
        bubble.scaleX = s; bubble.scaleY = s
    }

    override fun onPartialResults(partial: Bundle?) {
        val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        if (!t.isNullOrBlank()) showLabel(t)
    }

    override fun onResults(results: Bundle?) {
        if (state != State.LISTENING) return
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
        if (text.isNullOrEmpty()) {
            onNothingHeard()
        } else {
            silentRetries = 0
            handleUtterance(text)
        }
    }

    private val triedRecognizers = HashSet<String>()
    private var recognizerComponent: ComponentName? = null

    /** Installed speech recognition services, Google's first (phone makers' ones often lack Vietnamese). */
    private fun recognitionServices(): List<ComponentName> =
        packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .sortedBy {
                when (it.packageName) {
                    "com.google.android.googlequicksearchbox" -> 0
                    "com.google.android.tts" -> 1
                    else -> 2
                }
            }

    private fun createRecognizer(): SpeechRecognizer {
        val comp = recognizerComponent
            ?: recognitionServices().firstOrNull { it.flattenToString() !in triedRecognizers }
        recognizerComponent = comp
        return if (comp != null) SpeechRecognizer.createSpeechRecognizer(this, comp)
        else SpeechRecognizer.createSpeechRecognizer(this)
    }

    /** Current recognizer can't do this language: move on to the next installed one. */
    private fun tryNextRecognizer(): Boolean {
        recognizerComponent?.let { triedRecognizers.add(it.flattenToString()) }
        val next = recognitionServices().firstOrNull { it.flattenToString() !in triedRecognizers }
            ?: return false
        recognizer?.destroy()
        recognizer = null
        recognizerComponent = next
        return true
    }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Lỗi mạng khi nhận giọng nói"
        SpeechRecognizer.ERROR_AUDIO -> "Lỗi micro (ứng dụng khác đang dùng?)"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Nhận giọng nói quá nhiều lần, thử lại sau"
        else -> "Lỗi nhận giọng nói ($error)"
    }

    override fun onError(error: Int) {
        if (state != State.LISTENING) return
        when (error) {
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                setState(State.IDLE)
                if (tryNextRecognizer()) {
                    handler.postDelayed(retryListening, 300)
                } else {
                    triedRecognizers.clear()
                    recognizerComponent = null
                    recognizer?.destroy()
                    recognizer = null
                    endSession()
                    toastLabel(
                        "Máy chưa nhận được giọng tiếng Việt. Cài/cập nhật app \"Google\" trên Play Store " +
                            "(và tải gói Tiếng Việt trong Speech Recognition & Synthesis).", 9000
                    )
                }
            }
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onNothingHeard()
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                recognizer?.cancel()
                setState(State.IDLE)
                handler.postDelayed(restartListening, 600)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                endSession()
                toastLabel("Thiếu quyền micro")
            }
            else -> {
                setState(State.IDLE)
                if (sessionActive && ++silentRetries <= 3) {
                    handler.postDelayed(restartListening, 1500)
                } else {
                    endSession()
                    toastLabel(errorText(error))
                }
            }
        }
    }

    private fun onNothingHeard() {
        setState(State.IDLE)
        showLabel("")
        // In the hands-free loop keep listening, but give up after a while to save battery.
        if (sessionActive && ++silentRetries <= 20) {
            handler.postDelayed(restartListening, 300)
        } else if (sessionActive) {
            endSession()
            toastLabel("Không nghe thấy gì, đã dừng")
        }
    }

    private fun handleUtterance(text: String) {
        val norm = text.lowercase(Locale.ROOT).trim().trimEnd('.', '!')
        if (norm in setOf("kết thúc hội thoại", "tắt nghe", "stop listening", "end conversation")) {
            endSession()
            toastLabel("Đã dừng hội thoại")
            return
        }
        val bridge = ClaudeBridgeService.instance
        if (bridge == null) {
            endSession()
            toastLabel("Chưa bật Trợ năng cho Claude Voice")
            return
        }
        spokenLen = 0
        pendingUtterances = 0
        responseDone = false
        setState(State.WAITING)
        showLabel("Bạn: $text")
        bridge.sendMessage(text, this)
    }

    // ---------------------------------------------------------------- Claude reply

    override fun onResponseUpdate(text: String) {
        if (responseDone) return
        if (Prefs.autoRead(this)) speakNew(text, final = false)
    }

    override fun onResponseDone(text: String) {
        if (responseDone) return
        responseDone = true
        if (Prefs.autoRead(this)) speakNew(text, final = true)
        if (pendingUtterances <= 0) afterReply()
    }

    override fun onBridgeError(message: String) {
        responseDone = true
        endSession()
        toastLabel(message, 5000)
    }

    /** Speaks the not-yet-spoken part of [full]; while streaming, only up to the last full sentence. */
    private fun speakNew(full: String, final: Boolean) {
        val engine = tts ?: return
        if (!ttsReady) return
        val rest = full.substring(min(spokenLen, full.length))
        val cut = if (final) rest.length else TextCleaner.lastSentenceEnd(rest)
        if (cut <= 0) return
        spokenLen += cut
        val lang = Prefs.lang(this)
        val clean = TextCleaner.forSpeech(rest.substring(0, cut), Prefs.skipCode(this), lang)
        if (clean.isBlank()) return
        for (piece in TextCleaner.split(clean)) {
            pendingUtterances++
            engine.speak(piece, TextToSpeech.QUEUE_ADD, null, "u${utteranceSeq++}")
        }
        setState(State.SPEAKING)
        showLabel(clean.take(140))
    }

    private fun afterReply() {
        setState(State.IDLE)
        handler.postDelayed(hideLabel, 2500)
        if (continuous && sessionActive) handler.postDelayed(restartListening, 400)
    }

    /** Stops reading aloud and (if Claude is still writing) presses Claude's Stop button. */
    private fun interruptReply() {
        if (state != State.SPEAKING && state != State.WAITING) return
        tts?.stop()
        pendingUtterances = 0
        responseDone = true
        ClaudeBridgeService.instance?.cancelTracking(clickStop = true)
        setState(State.IDLE)
    }

    private fun endSession() {
        sessionActive = false
        silentRetries = 0
        handler.removeCallbacks(restartListening)
        recognizer?.cancel()
        interruptReply()
        setState(State.IDLE)
    }

    // ---------------------------------------------------------------- TTS

    private val triedEngines = HashSet<String>()
    private var currentEngine: String? = null

    /** Next installed TTS engine to try (Google first), or null if all were tried. */
    private fun nextEngine(engine: TextToSpeech): String? =
        engine.engines.map { it.name }
            .sortedBy { if (it == "com.google.android.tts") 0 else 1 }
            .firstOrNull { it !in triedEngines }

    private fun switchEngine(name: String) {
        tts?.shutdown()
        currentEngine = name
        tts = TextToSpeech(this, this, name)
    }

    override fun onInit(status: Int) {
        val engine = tts ?: return
        val name = currentEngine ?: engine.defaultEngine
        triedEngines.add(name)
        val res = if (status == TextToSpeech.SUCCESS)
            engine.setLanguage(Locale.forLanguageTag(Prefs.lang(this)))
        else TextToSpeech.LANG_NOT_SUPPORTED
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            // The default engine (often the phone maker's) may lack Vietnamese: try other installed engines.
            val next = nextEngine(engine)
            if (next != null) {
                switchEngine(next)
                return
            }
            toastLabel(
                "Máy chưa có giọng đọc cho ngôn ngữ này. Cài \"Dịch vụ lời nói của Google\" (Speech Services by Google) " +
                    "trên Play Store, rồi tải giọng Tiếng Việt trong đó.", 8000
            )
            if (status != TextToSpeech.SUCCESS) return
        }
        engine.setSpeechRate(Prefs.speechRate(this))
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                handler.post { utteranceFinished() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                handler.post { utteranceFinished() }
            }
            override fun onStop(id: String?, interrupted: Boolean) {}
        })
        ttsReady = true
    }

    private fun utteranceFinished() {
        if (pendingUtterances <= 0) return
        pendingUtterances--
        if (pendingUtterances == 0) {
            if (responseDone) afterReply() else setState(State.WAITING)
        }
    }
}
