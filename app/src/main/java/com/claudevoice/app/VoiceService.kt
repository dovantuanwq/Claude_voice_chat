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
import android.os.SystemClock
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
class VoiceService : Service(), TextToSpeech.OnInitListener,
    ClaudeBridgeService.Listener {

    enum class State { IDLE, GUARD, LISTENING, CONFIRM, WAITING, SPEAKING }

    companion object {
        const val ACTION_STOP = "com.claudevoice.app.STOP"
        const val ACTION_DUMP = "com.claudevoice.app.DUMP"
        private const val CHANNEL = "voice"
        private const val NOTIF_ID = 1
        private const val ON_DEVICE = "ondevice"
        private const val DEFAULT = "default"
        private const val GOOGLE_APP = "com.google.android.googlequicksearchbox"

        @Volatile
        var running = false
            private set

        /** The live service, for the automated tests. */
        @Volatile
        var instance: VoiceService? = null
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

    var state = State.IDLE
        private set

    /** Everything handed to TTS, for the automated tests and the log. */
    val spokenLog = ArrayList<String>()
    internal var sessionActive = false // continuous mode loop running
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
        instance = this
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
        instance = null
        handler.removeCallbacksAndMessages(null)
        stopOwnerGuard()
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
                    } else if (state == State.CONFIRM) {
                        // Tap during the send delay = cancel that message.
                        cancelPendingSend(showToast = true)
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
                        if (pttStarted) finishListening()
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
                resetWake()
                lastWakeActivity = SystemClock.uptimeMillis()
                listenAgain()
            }
            state == State.CONFIRM || state == State.SPEAKING || state == State.WAITING -> {
                // Cancel / interrupt, then let the user speak again. A tap is explicit intent,
                // so with the voice guard on, start the message right away.
                if (state == State.CONFIRM) cancelPendingSend(showToast = false) else interruptReply()
                if (ownerMode) onOwnerDetected() else startListening()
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
            State.LISTENING -> 0xFFE53935.toInt() to when {
                !wakeMode -> "👂"
                wakeCollecting -> "📝"
                else -> "💤"
            }
            State.WAITING -> 0xFFFB8C00.toInt() to "⏳"
            State.SPEAKING -> 0xFF43A047.toInt() to "🔊"
            State.CONFIRM -> 0xFF8E24AA.toInt() to "✉️"
            State.GUARD -> 0xFF37474F.toInt() to "🔐"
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
    //
    // A fresh SpeechRecognizer is created for every listening session and callbacks from older
    // sessions are ignored: a late ERROR_CLIENT from a cancelled session must never hit the new one.

    internal var recSession = 0
        private set
    private var readyForSpeech = false
    private var candidateIndex = 0
    private var rotations = 0

    /**
     * Recognisers to try, best first. Keys: "ondevice" (Android 12+ system on-device recogniser,
     * the supported way to use Google's offline engine), "default" (system default service), or a
     * flattened service ComponentName. Order: the one that last worked, the Google app (online,
     * best Vietnamese), on-device, other services, then the default.
     */
    internal fun candidates(): List<String> {
        val installed = packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            // The Claude app ships its own recogniser that only serves Claude (always ERROR_CLIENT for us).
            .filter { it.packageName != ClaudeBridgeService.CLAUDE_PKG && it.packageName != packageName }
        val keys = ArrayList<String>()
        installed.filter { it.packageName == GOOGLE_APP }.forEach { keys.add(it.flattenToString()) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            keys.add(ON_DEVICE)
        }
        // Bound directly, Google's speech-services recogniser refuses other apps (error 11): try it late.
        installed.filter { it.packageName != GOOGLE_APP }
            .sortedBy { if (it.packageName == "com.google.android.tts") 1 else 0 }
            .forEach { keys.add(it.flattenToString()) }
        keys.add(DEFAULT)
        val saved = Prefs.recognizer(this)
        if (saved in keys) {
            keys.remove(saved)
            keys.add(0, saved)
        }
        return keys
    }

    private fun currentCandidate(): String {
        val list = candidates()
        return list[candidateIndex.coerceIn(0, list.size - 1)]
    }

    private fun recognitionAvailable(): Boolean =
        SpeechRecognizer.isRecognitionAvailable(this) || candidates().size > 1

    private fun createRecognizerFor(key: String): SpeechRecognizer = when {
        key == ON_DEVICE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        key == DEFAULT || key == ON_DEVICE -> SpeechRecognizer.createSpeechRecognizer(this)
        else -> SpeechRecognizer.createSpeechRecognizer(this, ComponentName.unflattenFromString(key))
    }

    private fun recognizerIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.lang(this@VoiceService))
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        // How long a pause ends the sentence (user setting). Push-to-talk ends on release anyway,
        // so allow at least 3 s of pause there.
        val silence = Prefs.silenceMs(this@VoiceService).let { if (continuous) it else maxOf(it, 3000) }.toLong()
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silence)
    }

    /** @return true if listening actually started. */
    internal fun startListening(): Boolean {
        handler.removeCallbacks(restartListening)
        handler.removeCallbacks(retryListening)
        if (ClaudeBridgeService.instance == null) {
            toastLabel("Chưa bật Trợ năng cho Claude Voice")
            sessionActive = false
            setState(State.IDLE)
            return false
        }
        if (!recognitionAvailable()) {
            toastLabel("Máy không có dịch vụ nhận giọng nói (cài app Google)")
            sessionActive = false
            setState(State.IDLE)
            return false
        }
        tts?.stop()
        recognizer?.destroy()
        recognizer = null

        val key = currentCandidate()
        val rec = try {
            createRecognizerFor(key)
        } catch (e: Exception) {
            Logbook.add("create recognizer $key failed: $e")
            return rotateRecognizer("create failed")
        }
        val session = ++recSession
        readyForSpeech = false
        rec.setRecognitionListener(SessionListener(session))
        recognizer = rec

        setState(State.LISTENING)
        showLabel(
            when {
                !wakeMode -> "Đang nghe…"
                wakeCollecting && !Prefs.wakeWords(this) -> "🔓 Đang nghe…"
                wakeCollecting -> "📝 $wakeBuffer\n(nói \"OK Claude\" để gửi)"
                else -> "Nói \"Claude ơi …\", kết thúc bằng \"OK Claude\""
            }
        )
        Logbook.add("listen #$session via $key lang=${Prefs.lang(this)}")
        rec.startListening(recognizerIntent())
        armListenWatchdogs(session)
        return true
    }

    private var listenWatchdog: Runnable? = null
    private var readyWatchdog: Runnable? = null

    /**
     * Some recognition services hang silently (never ready, or never finish). Don't wait forever:
     * not ready within 6 s -> try another service; still listening after 60 s -> stop.
     */
    private fun armListenWatchdogs(session: Int) {
        listenWatchdog?.let { handler.removeCallbacks(it) }
        readyWatchdog?.let { handler.removeCallbacks(it) }
        readyWatchdog = Runnable {
            if (session == recSession && state == State.LISTENING && !readyForSpeech) {
                stopRecognizer()
                rotateRecognizer("not ready after 6s")
            }
        }.also { handler.postDelayed(it, 6000) }
        listenWatchdog = Runnable {
            if (session == recSession && state == State.LISTENING) {
                Logbook.add("listen #$session: still listening after 60s, stopping")
                stopRecognizer()
                onNothingHeard()
            }
        }.also { handler.postDelayed(it, 60000) }
    }

    /** Invalidates the current recognition session; its late callbacks are dropped. */
    private fun stopRecognizer() {
        recSession++
        recognizer?.cancel()
    }

    private fun cancelListening() {
        stopRecognizer()
        showLabel("")
        setState(State.IDLE)
    }

    /** Push-to-talk release: finish the current utterance. */
    private fun finishListening() {
        if (state == State.LISTENING) recognizer?.stopListening()
    }

    /** Switch to the next recognition service and retry; false when every one was tried. */
    private fun rotateRecognizer(reason: String): Boolean {
        val total = candidates().size
        rotations++
        Logbook.add("recognizer rotate ($reason), tried $rotations/$total")
        setState(State.IDLE)
        if (rotations < total) {
            candidateIndex = (candidateIndex + 1) % total
            handler.postDelayed(retryListening, 300)
            return true
        }
        rotations = 0
        candidateIndex = 0
        endSession()
        val msg = when {
            servicesMissingMic.isNotEmpty() ->
                "Bộ nhận giọng nói của Google chưa có quyền Micro. Mở app Claude Voice và bấm " +
                    "nút \"Cấp quyền micro cho ...\" bên cạnh dấu ❌."
            !hasGoogleApp() ->
                "Máy chưa nhận được giọng tiếng Việt. Cài app \"Google\" (biểu tượng chữ G) trên Play Store."
            else ->
                "Máy chưa nhận được giọng tiếng Việt. Cập nhật app \"Google\" trên Play Store."
        }
        Logbook.add("recognizer: all failed; missing mic=$servicesMissingMic googleApp=${hasGoogleApp()}")
        servicesMissingMic.clear()
        toastLabel(msg, 10000)
        return false
    }

    private var downloadRequested = false

    /** On-device recogniser lacks the language pack: ask the system to download it (Android 13+). */
    private fun requestModelDownload() {
        if (currentCandidate() != ON_DEVICE || downloadRequested) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        downloadRequested = true
        try {
            recognizer?.triggerModelDownload(recognizerIntent())
            Logbook.add("on-device: requested ${Prefs.lang(this)} model download")
            toastLabel("Đang tải gói nhận giọng nói ${Prefs.lang(this)}… thử lại sau ít phút", 6000)
        } catch (e: Exception) {
            Logbook.add("on-device: model download failed: $e")
        }
    }

    /** Recognition-service packages that reported ERROR_INSUFFICIENT_PERMISSIONS although we hold the mic. */
    private val servicesMissingMic = HashSet<String>()

    private fun hasGoogleApp(): Boolean =
        packageManager.getLaunchIntentForPackage(GOOGLE_APP) != null

    /** The current service works: remember it for next time. */
    private fun recognizerWorks() {
        rotations = 0
        Prefs.setRecognizer(this, currentCandidate())
        candidateIndex = 0
    }

    /** Retry with another recognizer, in either mode. */
    private val retryListening = Runnable {
        if (state == State.IDLE) startListening()
    }

    private val restartListening = Runnable {
        if (sessionActive && state == State.IDLE) listenAgain()
    }

    private inner class SessionListener(private val id: Int) : RecognitionListener {
        private fun live() = id == recSession && state == State.LISTENING

        override fun onReadyForSpeech(p: Bundle?) {
            if (live()) readyForSpeech = true
        }
        override fun onBeginningOfSpeech() {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(t: Int, p: Bundle?) {}

        override fun onRmsChanged(rms: Float) {
            if (!live()) return
            val s = 1f + rms.coerceIn(0f, 10f) / 40f
            bubble.scaleX = s; bubble.scaleY = s
        }

        override fun onPartialResults(partial: Bundle?) {
            if (!live()) return
            val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) onPartial(id, t)
        }

        override fun onResults(results: Bundle?) {
            if (!live()) return
            handler.removeCallbacks(partialEndpoint)
            lastPartial = ""
            recognizerWorks()
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            Logbook.add("results #$id: ${text ?: "(empty)"}")
            if (text.isNullOrEmpty()) onNothingHeard() else {
                silentRetries = 0
                onHeard(text)
            }
        }

        override fun onError(error: Int) {
            Logbook.add("error #$id: $error (current #$recSession, ready=$readyForSpeech, state=$state)")
            if (!live()) return
            onRecognitionError(error)
        }
    }

    // ---------------------------------------------------------------- end of speech

    private var lastPartial = ""
    private var partialSession = 0

    /**
     * Google decides the sentence is over only after the *sound* goes quiet, so background
     * noise can keep it listening for many seconds. We end it ourselves when the recognised
     * *words* stop changing for the pause the user chose (noise produces no new words),
     * and almost at once after the end phrase ("OK Claude").
     */
    internal fun onPartial(id: Int, text: String) {
        if (id != recSession || state != State.LISTENING) return
        showLabel(if (wakeCollecting) "📝 $wakeBuffer $text" else text)
        if (!continuous) return // push-to-talk ends on release
        // The same words again (noise, re-scoring) don't restart the pause.
        if (text == lastPartial && id == partialSession) return
        lastPartial = text
        partialSession = id
        handler.removeCallbacks(partialEndpoint)
        val quick = wakeMode && Prefs.wakeWords(this) && KeywordMatcher.find(text, KeywordMatcher.parseList(Prefs.wakeEnd(this))) != null
        handler.postDelayed(partialEndpoint, if (quick) 500L else Prefs.silenceMs(this).toLong())
    }

    private val partialEndpoint = Runnable {
        if (partialSession != recSession || state != State.LISTENING || lastPartial.isBlank()) return@Runnable
        val text = lastPartial.trim()
        Logbook.add("results #$partialSession (words stopped changing): $text")
        stopRecognizer()
        lastPartial = ""
        recognizerWorks()
        silentRetries = 0
        onHeard(text)
    }

    internal fun onRecognitionError(error: Int) {
        when (error) {
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                requestModelDownload()
                rotateRecognizer("language $error")
            }
            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                // Failing before it was even ready means this service doesn't work for us: try another.
                if (!readyForSpeech) rotateRecognizer("error $error before ready")
                else onNothingHeard()
            }
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                recognizerWorks()
                onNothingHeard()
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                stopRecognizer()
                setState(State.IDLE)
                handler.postDelayed(retryListening, 600)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    // We have the mic: it is the recognition service's own app that lacks it.
                    val key = currentCandidate()
                    servicesMissingMic.add(ComponentName.unflattenFromString(key)?.packageName ?: key)
                    rotateRecognizer("service lacks mic permission")
                } else {
                    endSession()
                    toastLabel("Claude Voice chưa có quyền micro")
                }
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

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER -> "Lỗi mạng khi nhận giọng nói"
        SpeechRecognizer.ERROR_AUDIO -> "Lỗi micro (ứng dụng khác đang dùng?)"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Nhận giọng nói quá nhiều lần, thử lại sau"
        else -> "Lỗi nhận giọng nói ($error)"
    }

    private fun onNothingHeard() {
        setState(State.IDLE)
        if (wakeMode && sessionActive) {
            // Waiting for "Claude ơi": keep listening, but stop after 30 idle minutes to save battery.
            if (SystemClock.uptimeMillis() - lastWakeActivity > 30 * 60_000L) {
                endSession()
                toastLabel("30 phút không có ai gọi, đã dừng nghe")
            } else {
                handler.postDelayed(restartListening, 300)
            }
            return
        }
        showLabel("")
        // In the hands-free loop keep listening, but give up after a while to save battery.
        if (sessionActive && ++silentRetries <= 20) {
            handler.postDelayed(restartListening, 300)
        } else if (sessionActive) {
            endSession()
            toastLabel("Không nghe thấy gì, đã dừng")
        }
    }

    // ---------------------------------------------------------------- wake phrases

    private var wakeCollecting = false
    internal val isCollecting get() = wakeCollecting
    private var wakeBuffer = ""
    private var lastWakeActivity = 0L

    private val wakeMode get() = continuous && (Prefs.wakeWords(this) || ownerMode)

    /** Hands-free and only the enrolled voice may start a message. */
    internal val ownerMode
        get() = continuous && Prefs.ownerOnly(this) && Prefs.ownerVoice(this).isNotBlank() &&
            SpeakerGate.modelsAvailable(this)

    /** Next listening step in the hands-free loop. */
    private fun listenAgain() {
        if (ownerMode && !wakeCollecting) startOwnerGuard() else startListening()
    }

    // ---------------------------------------------------------------- owner voice guard

    private var micListener: SpeakerGate.MicListener? = null
    private var guardSession = 0

    /**
     * Waits for the owner's voice with our own microphone + on-device speaker check (no Google
     * recogniser, no beeps). The owner speaking (e.g. "Claude ơi") opens a message.
     */
    internal fun startOwnerGuard() {
        handler.removeCallbacks(restartListening)
        stopRecognizer()
        recognizer?.destroy()
        recognizer = null
        stopOwnerGuard()
        val session = ++guardSession
        setState(State.GUARD)
        showLabel(if (Prefs.wakeWords(this)) "🔐 Chỉ nghe giọng của bạn. Nói \"Claude ơi\" để bắt đầu"
                  else "🔐 Chỉ nghe giọng của bạn. Nói 1 câu để mở khoá")
        Logbook.add("owner guard on")
        handler.removeCallbacks(guardIdle)
        handler.postDelayed(guardIdle, 30 * 60_000L)
        micListener = SpeakerGate.MicListener(this) { seg -> onOwnerSegment(seg, session) }.also { it.start() }
    }

    private val guardIdle = Runnable {
        if (state == State.GUARD) {
            endSession()
            toastLabel("30 phút không có ai gọi, đã dừng nghe")
        }
    }

    internal fun stopOwnerGuard() {
        handler.removeCallbacks(guardIdle)
        micListener?.stop()
        micListener = null
    }

    /** Called on a background thread with one utterance of microphone audio. */
    internal fun onOwnerSegment(samples: FloatArray, session: Int = guardSession) {
        val score = try {
            SpeakerGate.ownerScore(this, samples)
        } catch (e: Exception) {
            Logbook.add("owner: scoring failed: $e")
            null
        } ?: return
        val threshold = Prefs.ownerThreshold(this)
        val ok = score >= threshold
        Logbook.add("owner: %.2fs score=%.2f threshold=%.2f %s".format(
            samples.size / SpeakerGate.SAMPLE_RATE.toFloat(), score, threshold, if (ok) "ACCEPT" else "reject"))
        handler.post {
            if (session != guardSession || state != State.GUARD) return@post
            if (ok) onOwnerDetected() else toastLabel("🔐 Không phải giọng đã đăng ký (%.2f)".format(score), 2000)
        }
    }

    private fun onOwnerDetected() {
        stopOwnerGuard()
        guardSession++
        try {
            android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 80)
                .startTone(android.media.ToneGenerator.TONE_PROP_ACK, 150)
        } catch (_: Exception) {
        }
        wakeCollecting = true
        wakeBuffer = ""
        lastWakeActivity = SystemClock.uptimeMillis()
        handler.removeCallbacks(wakeTimeout)
        handler.postDelayed(wakeTimeout, 60_000)
        setState(State.IDLE)
        startListening()
        showLabel(if (Prefs.wakeWords(this)) "📝 Mời bạn nói, kết thúc bằng \"OK Claude\"" else "🔓 Mời bạn nói")
    }

    /** Collecting a message for too long with nothing said: drop it. */
    private val wakeTimeout: Runnable = Runnable {
        if (wakeCollecting && !Prefs.wakeWords(this)) {
            // Voice guard without phrases: re-lock after a minute of silence (not mid-reply).
            if (state != State.LISTENING && state != State.IDLE) {
                handler.postDelayed(wakeTimeout, 60_000); return@Runnable
            }
            Logbook.add("owner: re-locked after 60 s")
            resetWake()
            if (ownerMode && sessionActive && state == State.LISTENING) { stopRecognizer(); startOwnerGuard() }
            return@Runnable
        }
        if (wakeCollecting) {
            Logbook.add("wake: timed out, dropping \"$wakeBuffer\"")
            resetWake()
            toastLabel("Quá 60 giây không nói tiếp, đã huỷ câu")
            if (state == State.LISTENING) setState(State.LISTENING)
            if (ownerMode && sessionActive && state == State.LISTENING) startOwnerGuard()
        }
    }

    private fun resetWake() {
        wakeCollecting = false
        wakeBuffer = ""
        handler.removeCallbacks(wakeTimeout)
    }

    /** A recognised utterance: apply wake phrases (hands-free) or strip them (push-to-talk). */
    internal fun onHeard(text: String) {
        val starts = KeywordMatcher.parseList(Prefs.wakeStart(this))
        val ends = KeywordMatcher.parseList(Prefs.wakeEnd(this))
        if (!wakeMode) {
            val t = KeywordMatcher.strip(text, starts, ends)
            if (t.isEmpty()) onNothingHeard() else queueSend(t)
            return
        }
        if (ownerMode && !wakeCollecting) {
            // Only the voice guard may open a message; ignore stray recognition results.
            Logbook.add("wake: ignored (voice guard, not collecting): $text")
            keepListening()
            return
        }
        if (!Prefs.wakeWords(this)) {
            // Voice guard unlocked, no phrases needed: every sentence is a message.
            lastWakeActivity = SystemClock.uptimeMillis()
            handler.removeCallbacks(wakeTimeout)
            handler.postDelayed(wakeTimeout, 60_000)
            val t = KeywordMatcher.strip(text, starts, ends)
            if (t.isEmpty()) keepListening() else queueSend(t)
            return
        }
        lastWakeActivity = SystemClock.uptimeMillis()
        val step = KeywordMatcher.step(wakeCollecting, wakeBuffer, text, starts, ends)
        Logbook.add("wake: heard \"$text\" -> collecting=${step.collecting} send=${step.send}")
        wakeCollecting = step.collecting
        wakeBuffer = step.buffer
        handler.removeCallbacks(wakeTimeout)
        when {
            step.send != null -> queueSend(step.send)
            wakeCollecting -> {
                handler.postDelayed(wakeTimeout, 60_000)
                keepListening()
                showLabel("📝 $wakeBuffer\n(nói \"OK Claude\" để gửi)")
            }
            else -> keepListening()
        }
    }

    /** Hands-free: carry on listening after an utterance that didn't produce a message. */
    private fun keepListening() {
        setState(State.IDLE)
        silentRetries = 0
        if (sessionActive) handler.postDelayed(restartListening, 200)
    }

    // ---------------------------------------------------------------- send delay

    private var pendingText: String? = null
    private var sendAt = 0L

    private val pendingTick = object : Runnable {
        override fun run() {
            val text = pendingText ?: return
            val left = sendAt - SystemClock.uptimeMillis()
            if (left <= 0) {
                pendingText = null
                handleUtterance(text)
            } else {
                showLabel("Gửi sau %.1fs (chạm để huỷ):\n%s".format(left / 1000f, text))
                handler.postDelayed(this, min(left, 100L))
            }
        }
    }

    /** Sends [text] after the user-set delay, during which a tap on the bubble cancels it. */
    internal fun queueSend(text: String) {
        val delay = Prefs.sendDelayMs(this)
        Logbook.add("heard: $text (send delay ${delay}ms)")
        if (delay <= 0) {
            handleUtterance(text)
            return
        }
        pendingText = text
        sendAt = SystemClock.uptimeMillis() + delay
        setState(State.CONFIRM)
        handler.removeCallbacks(pendingTick)
        handler.post(pendingTick)
    }

    internal fun cancelPendingSend(showToast: Boolean) {
        if (pendingText == null) return
        Logbook.add("send cancelled: $pendingText")
        pendingText = null
        handler.removeCallbacks(pendingTick)
        setState(State.IDLE)
        if (showToast) toastLabel("Đã huỷ, không gửi") else showLabel("")
    }

    internal fun handleUtterance(text: String) {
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
        val rest = full.substring(min(spokenLen, full.length))
        val cut = if (final) rest.length else TextCleaner.lastSentenceEnd(rest)
        if (cut <= 0) return
        spokenLen += cut
        val lang = Prefs.lang(this)
        val clean = TextCleaner.forSpeech(rest.substring(0, cut), Prefs.skipCode(this), lang)
        if (clean.isBlank()) return
        spokenLog.add(clean)
        Logbook.add("speak: ${clean.take(80)}")
        showLabel(clean.take(140))
        val engine = tts
        if (engine == null || !ttsReady) return
        for (piece in TextCleaner.split(clean)) {
            if (engine.speak(piece, TextToSpeech.QUEUE_ADD, null, "u${utteranceSeq++}") == TextToSpeech.SUCCESS) {
                pendingUtterances++
            }
        }
        if (pendingUtterances > 0) {
            setState(State.SPEAKING)
            pendingChars += clean.length
            armTtsWatchdog()
        }
    }

    private var pendingChars = 0

    /** If the TTS engine never reports "done" (seen with missing voices), don't stay stuck speaking. */
    private val ttsWatchdog = Runnable {
        if (pendingUtterances > 0) {
            Logbook.add("tts watchdog: no completion from engine, continuing")
            tts?.stop()
            pendingUtterances = 0
            pendingChars = 0
            if (responseDone) afterReply() else setState(State.WAITING)
        }
    }

    private fun armTtsWatchdog() {
        handler.removeCallbacks(ttsWatchdog)
        if (pendingUtterances > 0) {
            // Generous: ~6 characters per second at normal speed, plus slack.
            val ms = 8000L + (pendingChars * 170L / Prefs.speechRate(this).coerceAtLeast(0.5f)).toLong()
            handler.postDelayed(ttsWatchdog, ms)
        }
    }

    private fun afterReply() {
        setState(State.IDLE)
        handler.postDelayed(hideLabel, 2500)
        if (continuous && sessionActive) handler.postDelayed(restartListening, 400)
    }

    /** Stops reading aloud and (if Claude is still writing) presses Claude's Stop button. */
    private fun interruptReply() {
        if (state == State.CONFIRM) {
            cancelPendingSend(showToast = false)
            return
        }
        if (state != State.SPEAKING && state != State.WAITING) return
        tts?.stop()
        pendingUtterances = 0
        pendingChars = 0
        handler.removeCallbacks(ttsWatchdog)
        responseDone = true
        ClaudeBridgeService.instance?.cancelTracking(clickStop = true)
        setState(State.IDLE)
    }

    private fun endSession() {
        resetWake()
        guardSession++
        stopOwnerGuard()
        sessionActive = false
        silentRetries = 0
        handler.removeCallbacks(restartListening)
        handler.removeCallbacks(retryListening)
        stopRecognizer()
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
        Logbook.add("tts init engine=$name status=$status")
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
        Logbook.add("tts language ${Prefs.lang(this)} result=$res")
        engine.setSpeechRate(Prefs.speechRate(this))
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {
                Logbook.add("tts start $id")
            }
            override fun onDone(id: String?) {
                Logbook.add("tts done $id")
                handler.post { utteranceFinished() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                Logbook.add("tts error $id")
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
            pendingChars = 0
            handler.removeCallbacks(ttsWatchdog)
        } else {
            armTtsWatchdog()
        }
        if (pendingUtterances == 0) {
            if (responseDone) afterReply() else setState(State.WAITING)
        }
    }
}
