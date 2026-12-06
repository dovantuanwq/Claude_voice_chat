package com.claudevoice.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compares candidate speaker models (only when CI downloaded them). Logs results, never fails. */
@RunWith(AndroidJUnit4::class)
class ModelBenchmark {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val assets = inst.context.assets

    @Test
    fun compareModels() {
        val models = assets.list("")!!.filter { it.startsWith("bench-") && it.endsWith(".onnx") }
        assumeTrue("no benchmark models", models.isNotEmpty())
        fun wav(n: String) = SpeakerTest.readWav(assets.open("$n.wav").readBytes())
        val enroll = listOf("fangjun-sr-1", "fangjun-sr-2", "fangjun-sr-3").map { wav(it) }
        val same = listOf("fangjun-test-sr-1", "fangjun-test-sr-2").map { it to wav(it) }
        val other = listOf("leijun-sr-1", "leijun-test-sr-1", "leijun-test-sr-2", "liudehua-test-sr-1").map { it to wav(it) }

        // Trim silence with the VAD, as the app does with microphone audio.
        fun trimmed(x: FloatArray): FloatArray {
            val parts = ArrayList<FloatArray>()
            val seg = SpeakerGate.Segmenter(inst.targetContext) { parts.add(it) }
            seg.feed(x); seg.feed(FloatArray(16000)); seg.flush(); seg.release()
            return parts.fold(FloatArray(0)) { a, b -> a + b }.takeIf { it.isNotEmpty() } ?: x
        }

        for (m in models) {
            val t0 = System.currentTimeMillis()
            val ex = SpeakerEmbeddingExtractor(assets, SpeakerEmbeddingExtractorConfig(model = m, numThreads = 2))
            fun emb(x: FloatArray): FloatArray {
                val st = ex.createStream()
                st.acceptWaveform(x, 16000); st.inputFinished()
                val e = SpeakerGate.normalize(ex.compute(st)); st.release(); return e
            }
            for (variant in listOf("raw", "vad", "x32768")) {
                fun prep(x: FloatArray) = when (variant) {
                    "vad" -> trimmed(x)
                    "x32768" -> FloatArray(x.size) { x[it] * 32768f }
                    else -> x
                }
                val owner = SpeakerGate.average(enroll.map { emb(prep(it)) })
                val s = same.map { SpeakerGate.cosine(owner, emb(prep(it.second))) }
                val o = other.map { SpeakerGate.cosine(owner, emb(prep(it.second))) }
                Log.i("ClaudeVoiceBench", "%-60s %-6s same=%s other=%s margin=%.3f".format(
                    m, variant, s.joinToString { "%.3f".format(it) }, o.joinToString { "%.3f".format(it) },
                    s.minOrNull()!! - o.maxOrNull()!!))
            }
            Log.i("ClaudeVoiceBench", "$m dim=${ex.dim()} time=${System.currentTimeMillis() - t0}ms")
            ex.release()
        }
    }
}
