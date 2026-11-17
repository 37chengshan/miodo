package dev.pocketagent.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Debug-only end-to-end check of the on-device chain, driven by `--es voiceWav <path>` on
 * MainActivity. The emulator starts with `-no-audio`, so the microphone recorder is replaced by
 * [WavFileRecorder] and the audio goes through exactly what the UI would send: recorder -> WAV
 * limits -> [VoiceInput] -> [VoiceRouter] -> SenseVoice.
 *
 * It also installs the model on first use, so a fresh device proves the downloader too.
 */
object VoiceSelfTest {

    private const val TAG = "VoiceSelfTest"

    /** Runs on the IO dispatcher; returns the one-line summary it logged. */
    suspend fun run(context: Context, wavPath: String, log: (String) -> Unit = {}): String =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            log("wav=$wavPath")

            if (!ModelFiles.isInstalled(app)) {
                log("model missing, downloading")
                val downloader = ModelDownloader(ModelFiles.dir(app))
                val watcher = Thread {
                    var last = ""
                    while (!Thread.currentThread().isInterrupted) {
                        val state = downloader.progress.value
                        val line = "${state.phase} ${(state.fraction * 100).toInt()}% ${state.detail.orEmpty()}"
                        if (line != last) {
                            last = line
                            log("download $line")
                        }
                        try {
                            Thread.sleep(500)
                        } catch (e: InterruptedException) {
                            return@Thread
                        }
                    }
                }
                watcher.isDaemon = true
                watcher.start()
                try {
                    downloader.download()
                } finally {
                    watcher.interrupt()
                }
                log("model installed: ${ModelFiles.model(app).length()} bytes")
            }

            // The spec's on-device test: only the phone's own model, audio never leaves it.
            val settings = VoiceSettings(
                dev.pocketagent.secrets.PrefsKeyValueStore(
                    app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE),
                ),
            )
            settings.mode = VoiceMode.OnDevice

            val recorder = WavFileRecorder(File(wavPath))
            check(recorder.start()) { "cannot read $wavPath" }
            val pcm = recorder.stop()
            log("captured ${pcm.size} samples (${pcm.size * 1000L / Wav.RATE} ms)")

            val result = VoiceInput(app).transcribe(pcm)
            val summary = "engine=${result.engine} ms=${result.ms} text=${result.text}"
            log(summary)

            // Also on disk (app-private, readable through `run-as`), so the host can read it
            // without scraping logcat.
            runCatching { File(app.filesDir, "voice-selftest.txt").writeText(summary + "\n") }
            summary
        }

    /** Convenience for the debug entry point: runs and logs everything, swallowing failures. */
    fun runAndLog(context: Context, wavPath: String) {
        kotlinx.coroutines.runBlocking {
            try {
                run(context, wavPath) { Log.i(TAG, it) }
            } catch (e: Exception) {
                Log.e(TAG, "failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}
