package dev.pocketagent.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The sherpa-onnx call, behind an interface: the JVM tests use a fake because the native library
 * only exists on devices, while [OfflineAsr] (loading, limits, release) stays testable.
 */
fun interface OnDeviceRecognizer : AutoCloseable {
    /** [samples] are 16 kHz mono in [-1, 1]. */
    fun recognize(samples: FloatArray): String

    override fun close() {}
}

/**
 * SenseVoiceSmall (int8) on the phone. Nothing leaves the device.
 *
 * The recognizer is opened on the IO dispatcher the first time it is needed and kept for the whole
 * process (loading costs a second), one call at a time; [close] releases the native handle. A model
 * that is not fully downloaded is [AsrError.ModelMissing], never a crash inside JNI.
 */
class OfflineAsr(
    private val model: File,
    private val tokens: File,
    private val open: (File, File) -> OnDeviceRecognizer = { m, t -> SherpaSenseVoice.open(m, t) },
) : AsrEngine, AutoCloseable {

    private val lock = Any()
    private val calls = Mutex()

    @Volatile
    private var recognizer: OnDeviceRecognizer? = null

    override suspend fun transcribe(pcm: ShortArray): AsrResult {
        val started = System.nanoTime()
        if (!model.isFile || model.length() == 0L || !tokens.isFile || tokens.length() == 0L) {
            throw AsrError.ModelMissing
        }
        if (pcm.isEmpty()) return AsrResult("", AsrEngineKind.Offline, 0)
        val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
        // Both lazy creation and native recognition run under `calls` so `close()` can never release
        // the underlying JNI recognizer while a call is in flight or after an engine reference was obtained.
        val text = calls.withLock {
            withContext(Dispatchers.IO) {
                val engine = synchronized(lock) {
                    recognizer ?: open(model, tokens).also { recognizer = it }
                }
                engine.recognize(samples)
            }
        }
        return AsrResult(text.trim(), AsrEngineKind.Offline, (System.nanoTime() - started) / 1_000_000L)
    }

    /** Releases the native recognizer under [calls] lock so it never races with [transcribe]. */
    suspend fun closeAsync() {
        calls.withLock {
            closeLocked()
        }
    }

    override fun close() {
        if (calls.tryLock()) {
            try {
                closeLocked()
            } finally {
                calls.unlock()
            }
            return
        }
        runBlocking {
            calls.withLock {
                closeLocked()
            }
        }
    }

    private fun closeLocked() {
        synchronized(lock) {
            recognizer?.let { runCatching { it.close() } }
            recognizer = null
        }
    }

    companion object {
        private val singletons = HashMap<String, OfflineAsr>()

        /** One recognizer per model directory for the whole process (the model is heavy). */
        fun singleton(dir: File, model: File, tokens: File): OfflineAsr = synchronized(singletons) {
            singletons.getOrPut(dir.absolutePath) { OfflineAsr(model, tokens) }
        }

        /** Test hook: forget the cached recognizers (does not release them). */
        internal fun clearSingletons() = synchronized(singletons) { singletons.clear() }
    }
}

/** sherpa-onnx v2.0.1, SenseVoice int8, greedy decoding, language auto-detected. */
internal object SherpaSenseVoice {
    fun open(model: File, tokens: File): OnDeviceRecognizer {
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = Wav.RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = model.absolutePath,
                    language = "",
                    useInverseTextNormalization = true,
                ),
                numThreads = 2,
                modelType = "sense_voice",
                tokens = tokens.absolutePath,
                debug = false,
            ),
            decodingMethod = "greedy_search",
        )
        return SherpaRecognizer(OfflineRecognizer(config = config))
    }

    /** Attribution the About page owes: FunASR MODEL_LICENSE, model files under the SenseVoice name. */
    const val ATTRIBUTION = "SenseVoice (FunASR MODEL_LICENSE) · sherpa-onnx (Apache-2.0)"
}

private class SherpaRecognizer(private val recognizer: OfflineRecognizer) : OnDeviceRecognizer {

    override fun recognize(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, Wav.RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}
