package com.claudevoice.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.math.sqrt

/**
 * On-device speaker verification: a voice-activity detector cuts the microphone stream into
 * utterances, and a speaker-embedding model turns each one into a "voiceprint" vector that is
 * compared (cosine similarity) with the owner's enrolled voiceprint. Nothing leaves the phone.
 */
object SpeakerGate {
    const val SAMPLE_RATE = 16000
    private const val MODEL = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
    private const val VAD_MODEL = "silero_vad.onnx"

    /** Shorter utterances give unreliable voiceprints. */
    const val MIN_SEGMENT_SAMPLES = SAMPLE_RATE * 6 / 10

    private var extractor: SpeakerEmbeddingExtractor? = null

    fun modelsAvailable(ctx: Context): Boolean = try {
        val files = ctx.assets.list("")?.toSet().orEmpty()
        MODEL in files && VAD_MODEL in files
    } catch (e: Exception) {
        false
    }

    @Synchronized
    private fun extractor(ctx: Context): SpeakerEmbeddingExtractor =
        extractor ?: SpeakerEmbeddingExtractor(
            ctx.applicationContext.assets,
            SpeakerEmbeddingExtractorConfig(model = MODEL, numThreads = 2, debug = false, provider = "cpu")
        ).also {
            extractor = it
            Logbook.add("speaker model loaded, dim=${it.dim()}")
        }

    fun newVad(ctx: Context): Vad = Vad(
        ctx.applicationContext.assets,
        VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = VAD_MODEL,
                threshold = 0.5f,
                minSilenceDuration = 0.35f,
                minSpeechDuration = 0.3f,
                windowSize = 512,
                maxSpeechDuration = 10f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
        )
    )

    /** L2-normalised voiceprint of [samples] (16 kHz mono floats), or null if too short. */
    @Synchronized
    fun embed(ctx: Context, samples: FloatArray): FloatArray? {
        if (samples.size < MIN_SEGMENT_SAMPLES) return null
        val ex = extractor(ctx)
        val stream = ex.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            stream.inputFinished()
            if (!ex.isReady(stream)) return null
            return normalize(ex.compute(stream))
        } finally {
            stream.release()
        }
    }

    fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x
        val norm = sqrt(n).toFloat().takeIf { it > 0f } ?: return v
        return FloatArray(v.size) { v[it] / norm }
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        for (i in a.indices) dot += a[i] * b[i]
        return dot.toFloat() // both are normalised
    }

    /** Owner voiceprint = normalised mean of the enrolment voiceprints. */
    fun average(embeddings: List<FloatArray>): FloatArray {
        val dim = embeddings.first().size
        val sum = FloatArray(dim)
        for (e in embeddings) for (i in 0 until dim) sum[i] += e[i]
        return normalize(sum)
    }

    fun encode(v: FloatArray): String = v.joinToString(",")
    fun decode(s: String): FloatArray? =
        s.takeIf { it.isNotBlank() }?.split(',')?.mapNotNull { it.toFloatOrNull() }?.toFloatArray()

    /** Similarity of [samples] to the enrolled owner, or null if not enrolled / too short. */
    fun ownerScore(ctx: Context, samples: FloatArray): Float? {
        val owner = decode(Prefs.ownerVoice(ctx)) ?: return null
        val e = embed(ctx, samples) ?: return null
        return cosine(owner, e)
    }

    /** Splits audio into utterances with the VAD. Feed any chunk size; call [flush] at the end. */
    class Segmenter(ctx: Context, private val onSegment: (FloatArray) -> Unit) {
        private val vad = newVad(ctx)
        private var pending = FloatArray(0)

        fun feed(samples: FloatArray) {
            // The VAD expects whole windows of 512 samples.
            var buf = if (pending.isEmpty()) samples else pending + samples
            var off = 0
            while (buf.size - off >= 512) {
                vad.acceptWaveform(buf.copyOfRange(off, off + 512))
                off += 512
                drain()
            }
            pending = buf.copyOfRange(off, buf.size)
        }

        fun flush() {
            vad.flush()
            drain()
        }

        private fun drain() {
            while (!vad.empty()) {
                val seg = vad.front().samples
                vad.pop()
                onSegment(seg)
            }
        }

        fun release() = vad.release()
    }

    /** Microphone -> VAD -> [onSegment] on a background thread, until [stop]. */
    class MicListener(private val ctx: Context, private val onSegment: (FloatArray) -> Unit) {
        @Volatile private var running = false
        private var thread: Thread? = null

        @SuppressLint("MissingPermission")
        fun start() {
            if (running) return
            running = true
            thread = Thread({
                var rec: AudioRecord? = null
                var seg: Segmenter? = null
                try {
                    seg = Segmenter(ctx, onSegment)
                    val min = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    rec = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(min, SAMPLE_RATE * 2 * 2) // 2 s buffer: embedding takes a moment
                    )
                    rec.startRecording()
                    val shorts = ShortArray(1024)
                    while (running) {
                        val n = rec.read(shorts, 0, shorts.size)
                        if (n <= 0) continue
                        seg.feed(FloatArray(n) { shorts[it] / 32768f })
                    }
                } catch (e: Exception) {
                    Logbook.add("mic listener error: $e")
                } finally {
                    try { rec?.stop() } catch (_: Exception) {}
                    rec?.release()
                    seg?.release()
                }
            }, "owner-mic")
            thread!!.start()
        }

        /** Stops and waits until the microphone is released. */
        fun stop() {
            running = false
            thread?.join(1500)
            thread = null
        }
    }
}
