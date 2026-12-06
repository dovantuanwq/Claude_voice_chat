package com.claudevoice.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/** Setup screen: permissions, settings, start/stop the floating bubble. */
class MainActivity : Activity() {

    companion object {
        /** Google packages that provide speech recognition: Speech Services, then the Google app. */
        val GOOGLE_SPEECH_APPS = listOf(
            "com.google.android.googlequicksearchbox" to "Google",
            "com.google.android.tts" to "Nhận dạng và tổng hợp giọng nói của Google",
        )
    }

    private lateinit var col: LinearLayout
    private lateinit var micStatus: TextView
    private lateinit var overlayStatus: TextView
    private val googleRows = ArrayList<Triple<String, TextView, Button>>()
    private lateinit var ownerStatus: TextView
    private lateinit var ownerCheck: CheckBox
    private lateinit var a11yStatus: TextView
    private lateinit var claudeStatus: TextView
    private lateinit var startBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply { addView(col) })
        build()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun header(t: String) = col.addView(TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTextColor(Color.BLACK)
        setPadding(0, dp(20), 0, dp(6))
    })

    private fun note(t: String) = TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.DKGRAY)
    }.also { col.addView(it) }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
    }.also { col.addView(it) }

    private fun build() {
        header("1. Cấp quyền")
        micStatus = note("")
        button("Cấp quyền micro") {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
        }
        // One status line + button per Google speech app: each needs its own mic permission.
        for ((pkg, name) in GOOGLE_SPEECH_APPS) {
            val status = note("")
            val btn = button("Cấp quyền micro cho \"$name\"") {
                toast("Vào Quyền › Micro › Cho phép")
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
            }
            googleRows.add(Triple(pkg, status, btn))
        }
        overlayStatus = note("")
        button("Cho phép hiển thị trên ứng dụng khác") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        a11yStatus = note("")
        button("Bật Trợ năng \"Claude Voice\"") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        note(
            "Nếu Android báo \"Cài đặt bị hạn chế\": vào Cài đặt > Ứng dụng > Claude Voice > ⋮ (góc trên) > " +
                "\"Cho phép cài đặt bị hạn chế\", rồi bật lại Trợ năng."
        )
        claudeStatus = note("")

        header("2. Cách nói")
        val modeGroup = RadioGroup(this)
        val push = RadioButton(this).apply { text = "Giữ bong bóng để nói, thả ra để gửi"; id = View.generateViewId() }
        val cont = RadioButton(this).apply { text = "Nói liên tục (rảnh tay): chạm để bắt đầu"; id = View.generateViewId() }
        modeGroup.addView(push); modeGroup.addView(cont)
        modeGroup.check(if (Prefs.mode(this) == Prefs.MODE_CONTINUOUS) cont.id else push.id)
        modeGroup.setOnCheckedChangeListener { _, id ->
            Prefs.setMode(this, if (id == cont.id) Prefs.MODE_CONTINUOUS else Prefs.MODE_PUSH)
        }
        col.addView(modeGroup)
        note(
            "• Chạm/giữ bong bóng khi Claude đang đọc để ngắt lời.\n" +
                "• Chế độ liên tục: giữ lâu bong bóng hoặc nói \"kết thúc hội thoại\" để dừng.\n" +
                "• Kéo bong bóng để di chuyển."
        )

        col.addView(CheckBox(this).apply {
            text = "(Tuỳ chọn) Nói liên tục: chỉ gửi khi nói \"Claude ơi …\" và kết thúc bằng \"OK Claude\". Mặc định tắt: mỗi câu nói là một tin."
            isChecked = Prefs.wakeWords(this@MainActivity)
            setOnCheckedChangeListener { _, c -> Prefs.setWakeWords(this@MainActivity, c) }
        })
        note("Cách gọi bắt đầu (cách nhau bằng dấu phẩy, không cần dấu tiếng Việt):")
        col.addView(regexField(Prefs.wakeStart(this)) { Prefs.setWakeStart(this, it) }.apply { setSingleLine(false) })
        note("Cách nói kết thúc để gửi:")
        col.addView(regexField(Prefs.wakeEnd(this)) { Prefs.setWakeEnd(this, it) }.apply { setSingleLine(false) })
        note("Nếu máy nghe nhầm \"Claude\" thành từ khác, xem trong nhật ký (dòng \"wake: heard\") rồi thêm vào danh sách.")

        slider(
            "Im lặng bao lâu thì kết thúc câu", 500, 5000, 250,
            Prefs.silenceMs(this), { Prefs.setSilenceMs(this, it) },
            "Ngắn: gửi nhanh khi bạn ngừng nói. Dài: cho phép ngập ngừng giữa câu. " +
                "(Một số bộ nhận giọng nói của Google có thể bỏ qua cài đặt này.)"
        )
        slider(
            "Chờ trước khi gửi", 0, 5000, 250,
            Prefs.sendDelayMs(this), { Prefs.setSendDelayMs(this, it) },
            "Bong bóng màu tím ✉️ hiện câu bạn vừa nói; chạm vào bong bóng để huỷ, không gửi."
        )

        header("3. Ngôn ngữ & giọng đọc")
        val langGroup = RadioGroup(this)
        val vi = RadioButton(this).apply { text = "Tiếng Việt"; id = View.generateViewId() }
        val en = RadioButton(this).apply { text = "English"; id = View.generateViewId() }
        langGroup.addView(vi); langGroup.addView(en)
        langGroup.check(if (Prefs.lang(this).startsWith("en")) en.id else vi.id)
        langGroup.setOnCheckedChangeListener { _, id -> Prefs.setLang(this, if (id == en.id) "en-US" else "vi-VN") }
        col.addView(langGroup)

        val rateLabel = note("")
        val rate = SeekBar(this).apply {
            max = 15 // 0.5 .. 2.0
            progress = ((Prefs.speechRate(this@MainActivity) - 0.5f) * 10).toInt().coerceIn(0, 15)
        }
        fun showRate() { rateLabel.text = "Tốc độ đọc: %.1fx".format(0.5f + rate.progress / 10f) }
        showRate()
        rate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                Prefs.setSpeechRate(this@MainActivity, 0.5f + p / 10f); showRate()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(rate)

        col.addView(CheckBox(this).apply {
            text = "Tự đọc to câu trả lời của Claude"
            isChecked = Prefs.autoRead(this@MainActivity)
            setOnCheckedChangeListener { _, c -> Prefs.setAutoRead(this@MainActivity, c) }
        })
        col.addView(CheckBox(this).apply {
            text = "Bỏ qua code khi đọc (nên bật khi dùng Claude Code)"
            isChecked = Prefs.skipCode(this@MainActivity)
            setOnCheckedChangeListener { _, c -> Prefs.setSkipCode(this@MainActivity, c) }
        })
        note("Đổi ngôn ngữ/tốc độ: tắt rồi bật lại bong bóng để áp dụng.")

        header("4. Chỉ nghe giọng của bạn")
        ownerStatus = note("")
        ownerCheck = CheckBox(this).apply {
            text = "Nói liên tục: chỉ phản hồi giọng đã đăng ký"
            isChecked = Prefs.ownerOnly(this@MainActivity)
            setOnCheckedChangeListener { _, c -> Prefs.setOwnerOnly(this@MainActivity, c) }
        }
        col.addView(ownerCheck)
        note(
            "Khi bật: bong bóng 🔐 tự nghe bằng micro. Nói 1 câu bất kỳ, đúng giọng bạn thì kêu \"tíc\" " +
                "và mở khoá 🔓: từ đó mỗi câu bạn nói được gửi luôn. Im lặng 60 giây thì tự khoá lại. " +
                "Giọng người khác, TV bị bỏ qua khi đang khoá. " +
                "Mọi xử lý giọng nói diễn ra trên máy."
        )
        button("Đăng ký giọng của tôi") { startVoiceRecording(enroll = true) }
        button("Thử giọng (xem điểm giống)") { startVoiceRecording(enroll = false) }
        val thLabel = note("")
        val th = SeekBar(this).apply {
            max = 12 // 0.20 .. 0.80
            progress = ((Prefs.ownerThreshold(this@MainActivity) - 0.20f) / 0.05f).toInt().coerceIn(0, 12)
        }
        fun showTh() {
            thLabel.text = "Ngưỡng giống: %.2f (cao = khắt khe hơn, dễ từ chối nhầm giọng bạn)".format(0.20f + th.progress * 0.05f)
        }
        showTh()
        th.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                Prefs.setOwnerThreshold(this@MainActivity, 0.20f + p * 0.05f); showTh()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(th)

        header("5. Chạy")
        startBtn = button("Bật bong bóng & mở Claude") { start() }
        button("Tắt bong bóng") {
            startService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_STOP))
            handlerRefresh()
        }

        header("Nâng cao (khi app Claude đổi giao diện)")
        note("Nhãn nút Gửi (biểu thức chính quy):")
        col.addView(regexField(Prefs.sendRegex(this)) { Prefs.setSendRegex(this, it) })
        note("Nhãn nút Dừng (hiện khi Claude đang trả lời):")
        col.addView(regexField(Prefs.stopRegex(this)) { Prefs.setStopRegex(this, it) })
        note(
            "Gỡ lỗi: mở app Claude, kéo thanh thông báo xuống, bấm \"Chụp UI\" trên thông báo Claude Voice. " +
                "Sau đó quay lại đây bấm nút dưới để sao chép và gửi cho người phát triển."
        )
        button("Sao chép nhật ký hoạt động") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("claude-voice-log", Logbook.text()))
            toast("Đã sao chép nhật ký")
        }
        button("Sao chép cấu trúc màn hình đã chụp") {
            val dump = Prefs.lastDump(this)
            if (dump.isEmpty()) {
                toast("Chưa chụp. Dùng nút \"Chụp UI\" trên thông báo khi đang mở Claude.")
            } else {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("claude-ui", dump))
                toast("Đã sao chép ${dump.length} ký tự")
            }
        }
    }

    /** Labelled seek bar for a millisecond setting, shown in seconds. */
    private fun slider(title: String, min: Int, max: Int, step: Int, value: Int, save: (Int) -> Unit, hint: String) {
        val label = note("")
        fun show(ms: Int) { label.text = "%s: %.2fs".format(title, ms / 1000f) }
        val bar = SeekBar(this).apply {
            this.max = (max - min) / step
            progress = ((value.coerceIn(min, max) - min) / step)
        }
        show(min + bar.progress * step)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val ms = min + p * step
                save(ms); show(ms)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(bar)
        note(hint)
    }

    private val enrollSentences = listOf(
        "Hôm nay tôi muốn nhờ Claude giúp tôi một việc quan trọng.",
        "Claude ơi, hãy viết cho tôi một đoạn mã kiểm tra dữ liệu.",
        "Buổi sáng tôi thường đọc tin tức và uống một tách cà phê.",
        "Một, hai, ba, bốn, năm, sáu, bảy, tám, chín, mười.",
    )

    /**
     * Records from the microphone with the VAD. Enrol: collect ~12 s of speech and store the
     * averaged voiceprint. Test: score each utterance against the enrolled voiceprint.
     */
    private fun startVoiceRecording(enroll: Boolean) {
        if (!hasMic()) return toast("Cần cấp quyền micro trước")
        if (!SpeakerGate.modelsAvailable(this)) return toast("Bản cài này thiếu mô hình nhận diện giọng")
        if (!enroll && Prefs.ownerVoice(this).isBlank()) return toast("Hãy đăng ký giọng trước")
        if (VoiceService.running) {
            // The bubble may be using the microphone.
            startService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_STOP))
        }
        val msg = TextView(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        val embeddings = ArrayList<FloatArray>()
        var speechSamples = 0
        val needSamples = SpeakerGate.SAMPLE_RATE * 12
        var listener: SpeakerGate.MicListener? = null
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(if (enroll) "Đăng ký giọng" else "Thử giọng")
            .setView(msg)
            .setNegativeButton(if (enroll) "Huỷ" else "Xong") { _, _ -> }
            .setOnDismissListener { listener?.stop(); refresh() }
            .create()

        fun showEnroll() {
            val pct = (100 * speechSamples / needSamples).coerceAtMost(100)
            msg.text = "Đọc to, tự nhiên các câu sau (khoảng 12 giây):\n\n" +
                enrollSentences.joinToString("\n\n") { "• $it" } + "\n\nĐã thu: $pct%"
        }
        if (enroll) showEnroll() else msg.text = "Hãy nói một câu bất kỳ…"

        listener = SpeakerGate.MicListener(this) onSeg@{ seg ->
            if (enroll) {
                val e = SpeakerGate.embed(this, seg) ?: return@onSeg
                runOnUiThread {
                    embeddings.add(e)
                    speechSamples += seg.size
                    showEnroll()
                    if (speechSamples >= needSamples && embeddings.size >= 3) {
                        Prefs.setOwnerVoice(this, SpeakerGate.encode(SpeakerGate.average(embeddings)))
                        Logbook.add("owner enrolled from ${embeddings.size} utterances")
                        toast("Đã đăng ký giọng của bạn ✅")
                        dialog.dismiss()
                    }
                }
            } else {
                val score = SpeakerGate.ownerScore(this, seg) ?: return@onSeg
                val th = Prefs.ownerThreshold(this)
                runOnUiThread {
                    msg.text = "Điểm giống: %.2f (ngưỡng %.2f)\n%s\n\nNói tiếp để thử lại, hoặc bấm Xong."
                        .format(score, th, if (score >= th) "✅ Nhận ra giọng bạn" else "❌ Không khớp")
                }
            }
        }
        dialog.show()
        listener?.start()
    }

    private fun regexField(value: String, save: (String) -> Unit) = EditText(this).apply {
        setText(value)
        setSingleLine()
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = save(s?.toString().orEmpty())
        })
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasOverlay() = Settings.canDrawOverlays(this)
    private fun hasA11y() = ClaudeBridgeService.instance != null
    private fun hasClaude() = packageManager.getLaunchIntentForPackage(ClaudeBridgeService.CLAUDE_PKG) != null

    private fun isInstalled(pkg: String) = try {
        packageManager.getPackageInfo(pkg, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun hasMicPermission(pkg: String) =
        packageManager.checkPermission(Manifest.permission.RECORD_AUDIO, pkg) == PackageManager.PERMISSION_GRANTED

    /** Our accessibility service is switched on in system settings (it may still not be running). */
    private fun a11yEnabledInSettings(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.split(':').any { it.startsWith("$packageName/") }
    }

    private fun mark(ok: Boolean, t: String) = (if (ok) "✅ " else "❌ ") + t

    private fun refresh() {
        micStatus.text = mark(hasMic(), "Micro")
        for ((pkg, status, btn) in googleRows) {
            val name = GOOGLE_SPEECH_APPS.first { it.first == pkg }.second
            if (!isInstalled(pkg)) {
                status.text = "➖ Chưa cài app \"$name\""
                btn.visibility = View.GONE
            } else {
                val ok = hasMicPermission(pkg)
                status.text = mark(ok, "Micro cho \"$name\"")
                btn.visibility = if (ok) View.GONE else View.VISIBLE
            }
        }
        overlayStatus.text = mark(hasOverlay(), "Hiển thị trên ứng dụng khác")
        a11yStatus.text = when {
            hasA11y() -> mark(true, "Trợ năng Claude Voice")
            a11yEnabledInSettings() -> mark(false, "Trợ năng đã bật nhưng chưa chạy: tắt rồi bật lại")
            else -> mark(false, "Trợ năng Claude Voice đang tắt (máy tự tắt sau mỗi lần cài bản mới)")
        }
        claudeStatus.text = mark(hasClaude(), "Đã cài app Claude")
        val models = SpeakerGate.modelsAvailable(this)
        val enrolled = Prefs.ownerVoice(this).isNotBlank()
        ownerStatus.text = when {
            !models -> "❌ Bản cài này thiếu mô hình nhận diện giọng"
            enrolled -> mark(true, "Đã đăng ký giọng của bạn")
            else -> mark(false, "Chưa đăng ký giọng (bấm \"Đăng ký giọng của tôi\")")
        }
        ownerCheck.isEnabled = models && enrolled
        startBtn.text = if (VoiceService.running) "Bong bóng đang chạy — mở Claude" else "Bật bong bóng & mở Claude"
    }

    private fun handlerRefresh() = col.postDelayed({ refresh() }, 300)

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun start() {
        when {
            !hasMic() -> return toast("Cần cấp quyền micro trước")
            !hasOverlay() -> return toast("Cần cho phép hiển thị trên ứng dụng khác")
            !hasA11y() -> return toast("Cần bật Trợ năng \"Claude Voice\"")
        }
        if (!VoiceService.running) startForegroundService(Intent(this, VoiceService::class.java))
        packageManager.getLaunchIntentForPackage(ClaudeBridgeService.CLAUDE_PKG)?.let { startActivity(it) }
            ?: toast("Chưa cài app Claude")
        handlerRefresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }
}
