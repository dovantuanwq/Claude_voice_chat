package com.claudevoice.app

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Speaker verification with real recordings of three different people (sherpa-onnx test set):
 * enrol "fangjun" from three clips, then his other clips must score above the default threshold
 * and other speakers below it. Also runs the clips through the VAD segmenter.
 */
@RunWith(AndroidJUnit4::class)
class SpeakerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    private val testAssets = inst.context.assets

    companion object {
        /** 16-bit PCM mono WAV -> floats. */
        fun readWav(bytes: ByteArray): FloatArray {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var rate = 0
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4)
                val len = bb.getInt(pos + 4)
                if (id == "fmt ") {
                    rate = bb.getInt(pos + 12)
                    require(bb.getShort(pos + 10).toInt() == 1) { "mono expected" }
                    require(bb.getShort(pos + 22).toInt() == 16) { "16-bit expected" }
                }
                if (id == "data") {
                    require(rate == SpeakerGate.SAMPLE_RATE) { "16 kHz expected, got $rate" }
                    val n = minOf(len, bytes.size - pos - 8) / 2
                    return FloatArray(n) { bb.getShort(pos + 8 + it * 2) / 32768f }
                }
                pos += 8 + len + (len and 1)
            }
            error("no data chunk")
        }
    }

    private fun wav(name: String) = readWav(testAssets.open("$name.wav").readBytes())

    private fun score(owner: FloatArray, name: String): Float {
        val e = SpeakerGate.embed(ctx, wav(name))!!
        return SpeakerGate.cosine(owner, e)
    }

    @Test
    fun ownerAcceptedOthersRejected() {
        val owner = SpeakerGate.average(listOf("fangjun-sr-1", "fangjun-sr-2", "fangjun-sr-3").map {
            SpeakerGate.embed(ctx, wav(it))!!
        })
        val th = 0.45f
        val same = listOf("fangjun-test-sr-1", "fangjun-test-sr-2").map { it to score(owner, it) }
        val other = listOf("leijun-sr-1", "leijun-test-sr-1", "leijun-test-sr-2", "liudehua-test-sr-1")
            .map { it to score(owner, it) }
        Log.i("ClaudeVoiceTest", "same=$same other=$other")
        for ((n, s) in same) assertTrue("owner clip $n scored $s < $th (same=$same other=$other)", s >= th)
        for ((n, s) in other) assertTrue("other speaker $n scored $s >= $th (same=$same other=$other)", s < th)
    }

    @Test
    fun segmenterFindsSpeech() {
        val segs = ArrayList<FloatArray>()
        val seg = SpeakerGate.Segmenter(ctx) { segs.add(it) }
        val audio = wav("fangjun-test-sr-1")
        // Feed in odd-sized chunks like the microphone would, then 1 s of silence.
        var i = 0
        while (i < audio.size) {
            val n = minOf(777, audio.size - i)
            seg.feed(audio.copyOfRange(i, i + n)); i += n
        }
        seg.feed(FloatArray(SpeakerGate.SAMPLE_RATE))
        seg.flush()
        seg.release()
        val total = segs.sumOf { it.size }
        Log.i("ClaudeVoiceTest", "segments=${segs.size} speech=${total / 16000f}s of ${audio.size / 16000f}s")
        assertTrue("no speech found", segs.isNotEmpty())
        assertTrue("too little speech: $total of ${audio.size}", total > audio.size / 3)
    }
}
