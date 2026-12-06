package com.claudevoice.app

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end tests run on an emulator in CI, against the "fakeclaude" app that mimics the
 * Claude chat screen. CI grants the permissions and enables the accessibility service first.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class E2ETest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext

    private fun waitFor(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            var ok = false
            inst.runOnMainSync { ok = cond() }
            if (ok) return
            Thread.sleep(200)
        }
        throw AssertionError("Timed out waiting for: $what\n--- log ---\n${Logbook.text()}")
    }

    private fun openFakeClaude() {
        val i = ctx.packageManager.getLaunchIntentForPackage(ClaudeBridgeService.CLAUDE_PKG)
        assertNotNull("fakeclaude (com.anthropic.claude) must be installed", i)
        ctx.startActivity(i!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        waitFor(15000, "Claude app on screen") { ClaudeBridgeService.instance?.isClaudeOnScreen() == true }
        Thread.sleep(500)
    }

    private fun startVoiceService() {
        if (VoiceService.instance != null) return
        // Start from a visible activity so the microphone foreground service is allowed.
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        ctx.startForegroundService(Intent(ctx, VoiceService::class.java))
        waitFor(10000, "VoiceService running") { VoiceService.instance != null }
    }

    @Before
    fun setUp() {
        Prefs.setMode(ctx, Prefs.MODE_PUSH)
        Prefs.setLang(ctx, "vi-VN")
        Prefs.setAutoRead(ctx, true)
        Prefs.setSkipCode(ctx, true)
        Prefs.setSendDelayMs(ctx, 0)
        if (ClaudeBridgeService.instance == null) {
            // Starting the instrumentation restarts our process, which unbinds the accessibility
            // service: toggle it off and on so the system binds it into this process.
            val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val svc = "${ctx.packageName}/${ClaudeBridgeService::class.java.name}"
            shell(ui, "settings put secure enabled_accessibility_services null")
            Thread.sleep(1000)
            shell(ui, "settings put secure enabled_accessibility_services $svc")
            shell(ui, "settings put secure accessibility_enabled 1")
        }
        waitFor(30000, "accessibility service connected") { ClaudeBridgeService.instance != null }
    }

    private fun shell(ui: UiAutomation, cmd: String) {
        // Read the output fully so the command has finished before we continue.
        android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(cmd)).use { it.readBytes() }
        Thread.sleep(300)
    }

    @After
    fun dumpLog() {
        Log.i("ClaudeVoiceTest", "Logbook:\n" + Logbook.text())
    }

    /** The bridge types into Claude, taps Send and returns only the new reply, without code. */
    @Test
    fun a_bridgeSendsAndReadsReply() {
        openFakeClaude()
        val done = CountDownLatch(1)
        var reply = ""
        var error: String? = null
        val updates = ArrayList<String>()
        inst.runOnMainSync {
            ClaudeBridgeService.instance!!.sendMessage("xin chào thử nghiệm", object : ClaudeBridgeService.Listener {
                override fun onResponseUpdate(text: String) { updates.add(text) }
                override fun onResponseDone(text: String) { reply = text; done.countDown() }
                override fun onBridgeError(message: String) { error = message; done.countDown() }
            })
        }
        assertTrue("reply not finished in time\n${Logbook.text()}", done.await(60, TimeUnit.SECONDS))
        assertEquals(null, error)
        assertTrue("reply was: $reply", reply.contains("Bạn đã nói: xin chào thử nghiệm."))
        assertTrue("reply was: $reply", reply.contains("Đây là câu thứ hai của câu trả lời thử nghiệm!"))
        assertFalse("old message leaked: $reply", reply.contains("Tin nhắn cũ"))
        assertFalse("code not skipped: $reply", reply.contains("println"))
        assertFalse("UI label leaked: $reply", reply.lines().any { it.trim() == "Copy" })
        assertTrue("streaming updates expected, got ${updates.size}", updates.size >= 3)
    }

    /** Full voice flow minus the microphone: utterance -> Claude -> read aloud -> idle. */
    @Test
    fun b_voiceFlowReadsReplyAloud() {
        startVoiceService()
        openFakeClaude()
        inst.runOnMainSync {
            val s = VoiceService.instance!!
            s.spokenLog.clear()
            s.handleUtterance("kiểm tra giọng nói")
        }
        waitFor(5000, "waiting for Claude") { VoiceService.instance!!.state == VoiceService.State.WAITING }
        waitFor(90000, "reply read and back to idle") {
            val s = VoiceService.instance!!
            s.state == VoiceService.State.IDLE && s.spokenLog.isNotEmpty()
        }
        val spoken = VoiceService.instance!!.spokenLog.joinToString(" ")
        Log.i("ClaudeVoiceTest", "spoken: $spoken")
        assertTrue("spoken: $spoken", spoken.contains("Bạn đã nói: kiểm tra giọng nói."))
        assertTrue("spoken: $spoken", spoken.contains("câu thứ hai"))
        assertFalse("spoken: $spoken", spoken.contains("println"))
    }

    /**
     * Regression for "Lỗi nhận giọng nói (5)": start listening twice back to back. A late error
     * from the first, cancelled session must not end the second one with ERROR_CLIENT.
     */
    @Test
    fun c_recognizerRestartHasNoClientError() {
        startVoiceService()
        openFakeClaude()
        var available = false
        inst.runOnMainSync { available = SpeechRecognizer.isRecognitionAvailable(ctx) }
        assumeTrue("no speech recognition service on this emulator", available)

        inst.runOnMainSync { VoiceService.instance!!.startListening() }
        Thread.sleep(300)
        inst.runOnMainSync { VoiceService.instance!!.startListening() }
        waitFor(40000, "listening session to end") {
            VoiceService.instance!!.state != VoiceService.State.LISTENING
        }
        Thread.sleep(2000)
        val log = Logbook.text()
        Log.i("ClaudeVoiceTest", "recognizer log:\n$log")
        // Errors from stale sessions are logged with a different current id and ignored.
        val liveClientErrors = Regex("error #(\\d+): 5 \\(current #(\\d+)").findAll(log)
            .count { it.groupValues[1] == it.groupValues[2] }
        assertEquals("live ERROR_CLIENT seen:\n$log", 0, liveClientErrors)
    }

    /** The Claude app's private recogniser must never be used (it always fails for other apps). */
    @Test
    fun d_claudeRecognizerExcluded() {
        startVoiceService()
        var list: List<String> = emptyList()
        inst.runOnMainSync { list = VoiceService.instance!!.candidates() }
        Log.i("ClaudeVoiceTest", "candidates: $list")
        assertFalse("candidates: $list", list.any { it.startsWith(ClaudeBridgeService.CLAUDE_PKG + "/") })
    }

    /**
     * Seen on a real phone: Google's speech service answers ERROR_INSUFFICIENT_PERMISSIONS (9) when
     * *it* lacks the mic. We hold the mic, so this must rotate to another service, not give up.
     */
    @Test
    fun e_servicePermissionErrorRotates() {
        startVoiceService()
        openFakeClaude()
        inst.runOnMainSync {
            val s = VoiceService.instance!!
            s.startListening()
            s.onRecognitionError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        }
        Thread.sleep(1500)
        val log = Logbook.text()
        assertTrue("log:\n$log", log.contains("recognizer rotate (service lacks mic permission)"))
        // Let any retry settle so later tests start clean.
        waitFor(75000, "listening to end") { VoiceService.instance!!.state != VoiceService.State.LISTENING }
    }

    /** Send delay: the message waits (purple bubble), a tap cancels it, otherwise it is sent. */
    @Test
    fun f_sendDelayCancelAndSend() {
        startVoiceService()
        openFakeClaude()
        Prefs.setSendDelayMs(ctx, 2000)
        try {
            inst.runOnMainSync { VoiceService.instance!!.queueSend("tin bị huỷ") }
            waitFor(2000, "confirm state") { VoiceService.instance!!.state == VoiceService.State.CONFIRM }
            inst.runOnMainSync { VoiceService.instance!!.cancelPendingSend(showToast = true) }
            Thread.sleep(3000)
            assertFalse("cancelled message was sent:\n${Logbook.text()}", Logbook.text().contains("bridge send: tin bị huỷ"))

            val t0 = System.currentTimeMillis()
            inst.runOnMainSync { VoiceService.instance!!.queueSend("tin được gửi") }
            waitFor(10000, "message sent after delay") { Logbook.text().contains("bridge send: tin được gửi") }
            val waited = System.currentTimeMillis() - t0
            assertTrue("sent too early: ${waited}ms", waited >= 1800)
            waitFor(90000, "reply finished") { VoiceService.instance!!.state == VoiceService.State.IDLE }
        } finally {
            Prefs.setSendDelayMs(ctx, 0)
        }
    }

    /** Hands-free wake phrases: only "Claude ơi … OK Claude" is sent, across several utterances. */
    @Test
    fun g_wakePhrases() {
        startVoiceService()
        openFakeClaude()
        Prefs.setMode(ctx, Prefs.MODE_CONTINUOUS)
        Prefs.setWakeWords(ctx, true)
        val mark = Logbook.text().length
        fun newLog() = Logbook.text().let { if (it.length >= mark) it.substring(mark) else it }
        try {
            inst.runOnMainSync {
                val s = VoiceService.instance!!
                s.onHeard("tiếng tivi ở phòng bên")
                s.onHeard("Cloud ơi, viết cho tôi")
                s.onHeard("một câu chào")
            }
            Thread.sleep(1500)
            assertFalse("sent too early:\n${newLog()}", newLog().contains("bridge send: "))
            inst.runOnMainSync { VoiceService.instance!!.onHeard("buổi sáng. OK Claude") }
            waitFor(10000, "wake message sent") {
                Logbook.text().contains("bridge send: viết cho tôi một câu chào buổi sáng")
            }
            assertFalse(newLog().contains("bridge send: tiếng tivi"))
            waitFor(90000, "reply finished") { VoiceService.instance!!.state == VoiceService.State.IDLE }
        } finally {
            Prefs.setMode(ctx, Prefs.MODE_PUSH)
        }
    }

    /**
     * Voice guard: another person's voice is rejected; the enrolled voice opens a message that
     * is sent at "OK Claude". Audio is injected instead of the (silent) emulator microphone.
     */
    @Test
    fun h_ownerVoiceGuard() {
        val testAssets = inst.context.assets
        fun wav(n: String) = SpeakerTest.readWav(testAssets.open("$n.wav").readBytes())
        val owner = SpeakerGate.average(listOf("fangjun-sr-1", "fangjun-sr-2", "fangjun-sr-3").map {
            SpeakerGate.embed(ctx, wav(it))!!
        })
        Prefs.setOwnerVoice(ctx, SpeakerGate.encode(owner))
        Prefs.setOwnerOnly(ctx, true)
        Prefs.setOwnerThreshold(ctx, 0.5f)
        Prefs.setMode(ctx, Prefs.MODE_CONTINUOUS)
        Prefs.setWakeWords(ctx, false) // no "Claude ơi / OK Claude": unlocked -> every sentence is sent
        startVoiceService()
        openFakeClaude()
        val mark = Logbook.text().length
        fun newLog() = Logbook.text().let { if (it.length >= mark) it.substring(mark) else it }
        try {
            inst.runOnMainSync {
                val v = VoiceService.instance!!
                assertTrue(v.ownerMode); v.sessionActive = true; v.startOwnerGuard()
            }
            waitFor(3000, "guard state") { VoiceService.instance!!.state == VoiceService.State.GUARD }

            VoiceService.instance!!.onOwnerSegment(wav("leijun-test-sr-1"))
            Thread.sleep(1000)
            assertTrue("other voice not rejected:\n${newLog()}", newLog().contains("reject"))
            var st: VoiceService.State? = null
            inst.runOnMainSync { st = VoiceService.instance!!.state }
            assertTrue("state after other voice: $st", st == VoiceService.State.GUARD)

            VoiceService.instance!!.onOwnerSegment(wav("fangjun-test-sr-1"))
            // As soon as the message is open, inject what the owner says (the emulator's speech
            // recogniser hears only silence and may give up quickly).
            val end = System.currentTimeMillis() + 8000
            var injected = false
            while (!injected && System.currentTimeMillis() < end) {
                inst.runOnMainSync {
                    val v = VoiceService.instance!!
                    if (v.isCollecting) { v.onHeard("viết một câu chào"); injected = true }
                }
                if (!injected) Thread.sleep(20)
            }
            assertTrue("owner not accepted:\n${newLog()}", injected && newLog().contains("ACCEPT"))
            waitFor(10000, "message sent") { newLog().contains("bridge send: viết một câu chào") }

            // Still unlocked after the reply: the next sentence is sent without unlocking again.
            var injected2 = false
            val end2 = System.currentTimeMillis() + 90000
            while (!injected2 && System.currentTimeMillis() < end2) {
                inst.runOnMainSync {
                    val v = VoiceService.instance!!
                    if (v.state == VoiceService.State.LISTENING && v.isCollecting) { v.onHeard("cảm ơn bạn"); injected2 = true }
                }
                if (!injected2) Thread.sleep(50)
            }
            assertTrue("not listening (unlocked) after reply:\n${newLog()}", injected2)
            waitFor(10000, "second message sent") { newLog().contains("bridge send: cảm ơn bạn") }
            waitFor(90000, "reply finished") {
                VoiceService.instance!!.state.let {
                    it != VoiceService.State.WAITING && it != VoiceService.State.SPEAKING && it != VoiceService.State.CONFIRM
                }
            }
        } finally {
            inst.runOnMainSync { VoiceService.instance?.sessionActive = false }
            Prefs.setOwnerOnly(ctx, false)
            Prefs.setMode(ctx, Prefs.MODE_PUSH)
            inst.runOnMainSync { VoiceService.instance?.stopOwnerGuard() }
        }
    }

    /** Background noise keeps Google listening; we end once the words stop changing. */
    @Test
    fun i_endsWhenWordsStopChanging() {
        startVoiceService()
        openFakeClaude()
        Prefs.setMode(ctx, Prefs.MODE_CONTINUOUS)
        Prefs.setWakeWords(ctx, true)
        Prefs.setSilenceMs(ctx, 1500)
        try {
            var id = 0
            inst.runOnMainSync { val s = VoiceService.instance!!; s.sessionActive = true; s.startListening(); id = s.recSession }
            fun partial(t: String) = inst.runOnMainSync { VoiceService.instance!!.onPartial(id, t) }
            partial("Claude ơi")
            Thread.sleep(800)
            partial("Claude ơi kể chuyện")
            Thread.sleep(800)
            partial("Claude ơi kể chuyện cười")
            // Same words again (noise): must not restart the pause.
            Thread.sleep(700); partial("Claude ơi kể chuyện cười")
            val t0 = System.currentTimeMillis()
            waitFor(4000, "ended by stable words") { Logbook.text().contains("(words stopped changing): Claude ơi kể chuyện cười") }
            val waited = System.currentTimeMillis() - t0
            assertTrue("ended too late: ${waited}ms", waited < 1500)
            assertTrue(VoiceService.instance!!.isCollecting)

            // End phrase: finish almost immediately.
            waitFor(5000, "listening again") { VoiceService.instance!!.state == VoiceService.State.LISTENING }
            inst.runOnMainSync { id = VoiceService.instance!!.recSession }
            val t1 = System.currentTimeMillis()
            partial("nhé OK Claude")
            waitFor(10000, "sent") { Logbook.text().contains("bridge send: kể chuyện cười nhé") }
            assertTrue("end phrase slow: ${System.currentTimeMillis() - t1}ms", System.currentTimeMillis() - t1 < 1500)
            waitFor(90000, "reply finished") { VoiceService.instance!!.state == VoiceService.State.IDLE }
        } finally {
            Prefs.setSilenceMs(ctx, 1500)
            Prefs.setMode(ctx, Prefs.MODE_PUSH)
            inst.runOnMainSync { VoiceService.instance?.sessionActive = false }
        }
    }
}
