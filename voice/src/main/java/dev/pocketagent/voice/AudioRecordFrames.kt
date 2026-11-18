package dev.pocketagent.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An `AudioRecord` reduced to what this module needs. The real device is [AndroidMicDevice]; a JVM
 * test supplies its own, because `android.media.AudioRecord` has no behaviour off-device.
 */
interface MicDevice {
    /** The session the effects attach to; 0 when the platform did not give one. */
    val audioSessionId: Int

    fun startRecording()

    /** Fills [pcm]; returns the sample count, or ≤0 when the device is gone. */
    fun read(pcm: ShortArray): Int

    fun stop()

    fun release()
}

/** The real microphone: one `AudioRecord` in 16-bit mono at the configured rate. */
class AndroidMicDevice(
    private val rate: Int,
    private val bufferBytes: Int,
    private val source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
) : MicDevice {

    private val record: AudioRecord? = try {
        AudioRecord(
            source,
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
    } catch (e: Exception) {
        null
    }

    /** False when the device could not be opened; the caller then reports "no microphone". */
    val opened: Boolean get() = record != null

    override val audioSessionId: Int get() = record?.audioSessionId ?: 0

    override fun startRecording() {
        record?.startRecording()
    }

    override fun read(pcm: ShortArray): Int = record?.read(pcm, 0, pcm.size) ?: 0

    override fun stop() {
        runCatching { record?.stop() }
    }

    override fun release() {
        runCatching { record?.release() }
    }
}

/** Whether the platform effect is on, off, or unavailable — reported, never assumed. */
enum class EffectState {
    /** The device has no such effect (or the audio session has none). */
    Unavailable,

    /** The effect exists but `setEnabled(true)` either threw or left it disabled. */
    Failed,

    /** `getEnabled()` answered true after we asked for it. */
    Enabled,
}

/**
 * Where continuous frames come from. The microphone is one implementation; a WAV file or a
 * synthetic generator is another, which is what lets every rule above this be tested on a JVM.
 */
interface FrameSource {
    val config: DuplexConfig

    /** What the platform said about echo cancellation and noise suppression on this session. */
    val effects: EffectStates

    /** True between a successful [start] and [stop]. */
    val running: StateFlow<Boolean>

    /**
     * Starts capturing. Idempotent: a second call while running returns true without reopening the
     * device. False means the microphone could not be opened at all.
     */
    fun start(): Boolean

    /** Stops and releases the device. Idempotent, safe when never started. */
    fun stop()

    /**
     * Blocks until the next frame is available. [pcm] is reused between calls (no allocation on the
     * audio path); returns the sample count, or 0 when the source stopped.
     */
    fun read(pcm: ShortArray): Int
}

data class EffectStates(val echoCanceler: EffectState, val noiseSuppressor: EffectState) {
    /** True only when the platform confirmed AEC is on — the one state the barge gate may trust. */
    val echoCanceled: Boolean get() = echoCanceler == EffectState.Enabled
}

/**
 * The phone microphone, configured for voice chat: `VOICE_COMMUNICATION` capture
 * (`MODE_IN_COMMUNICATION` is the *playback* side and belongs to `AudioTrackSink`), with
 * [AcousticEchoCanceler] and [NoiseSuppressor] requested on this session and their real state
 * exposed through [effects].
 *
 * Two things this class refuses to do:
 * - claim AEC worked. `AcousticEchoCanceler.isAvailable()` says the device has such an effect, not
 *   that the route in use suppresses the speaker — that is a real-phone measurement (P0). [effects]
 *   only reports what `getEnabled()` answered after we asked.
 * - read into a shared buffer. [read] fills the caller's array, sized by the caller from
 *   [DuplexConfig.frameSamples]; a short read leaves the rest untouched and reports what was read.
 */
class AudioRecordFrames(
    override val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    private val open: (Int, Int) -> MicDevice? = { rate, bufferBytes ->
        AndroidMicDevice(rate, bufferBytes, source).takeIf { it.opened }
    },
    private val aec: (Int) -> EffectHandle = { session ->
        if (!AcousticEchoCanceler.isAvailable()) {
            EffectHandle.none()
        } else {
            runCatching { AcousticEchoCanceler.create(session) }.getOrNull()
                ?.let { effect ->
                    EffectHandle.wrap(
                        setEnabled = { on -> effect.enabled = on; 0 },
                        getEnabled = { effect.enabled },
                        release = { effect.release() },
                    )
                }
                ?: EffectHandle.none()
        }
    },
    private val ns: (Int) -> EffectHandle = { session ->
        if (!NoiseSuppressor.isAvailable()) {
            EffectHandle.none()
        } else {
            runCatching { NoiseSuppressor.create(session) }.getOrNull()
                ?.let { effect ->
                    EffectHandle.wrap(
                        setEnabled = { on -> effect.enabled = on; 0 },
                        getEnabled = { effect.enabled },
                        release = { effect.release() },
                    )
                }
                ?: EffectHandle.none()
        }
    },
) : FrameSource {

    /** An `AudioEffect` reduced to what this module needs; also lets a JVM fake a failed enable. */
    interface EffectHandle : AutoCloseable {
        /** Requests the effect and reports what the platform then says. */
        fun enable(): EffectState

        override fun close()

        companion object {
            fun none(): EffectHandle = object : EffectHandle {
                override fun enable(): EffectState = EffectState.Unavailable
                override fun close() = Unit
            }

            /** Wraps a real `AudioEffect`-like object: ([setEnabled], [getEnabled], [release]). */
            fun wrap(
                setEnabled: (Boolean) -> Int,
                getEnabled: () -> Boolean,
                release: () -> Unit,
            ): EffectHandle = object : EffectHandle {
                override fun enable(): EffectState = try {
                    setEnabled(true)
                    // Asking is the only honest source: setEnabled(SUCCESS) still leaves it off on
                    // some devices, and getEnabled is what the platform actually applies.
                    if (getEnabled()) EffectState.Enabled else EffectState.Failed
                } catch (e: Exception) {
                    EffectState.Failed
                }

                override fun close() = try {
                    release()
                } catch (e: Exception) {
                    // Releasing a dead session is not an error worth surfacing.
                }
            }
        }
    }

    private val _running = MutableStateFlow(false)
    override val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile private var effectsValue = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
    override val effects: EffectStates get() = effectsValue

    private val lock = Any()
    private var record: MicDevice? = null
    private var echo: EffectHandle? = null
    private var noise: EffectHandle? = null

    override fun start(): Boolean = synchronized(lock) {
        if (_running.value) return true
        val frameBytes = config.frameSamples * 2
        // Four frames of slack: enough for scheduling jitter, small enough that stop is quick.
        val bufferBytes = frameBytes * BUFFER_FRAMES
        val opened = try {
            open(config.sampleRate, bufferBytes)
        } catch (e: Exception) {
            null
        } ?: return false
        val session = runCatching { opened.audioSessionId }.getOrDefault(0)
        val aecHandle = try {
            aec(session)
        } catch (e: Exception) {
            EffectHandle.none()
        }
        val nsHandle = try {
            ns(session)
        } catch (e: Exception) {
            EffectHandle.none()
        }
        val aecState = try {
            aecHandle.enable()
        } catch (e: Exception) {
            EffectState.Failed
        }
        val nsState = try {
            nsHandle.enable()
        } catch (e: Exception) {
            EffectState.Failed
        }
        effectsValue = EffectStates(aecState, nsState)
        val started = try {
            opened.startRecording()
            true
        } catch (e: IllegalStateException) {
            false
        }
        if (!started) {
            runCatching { aecHandle.close() }
            runCatching { nsHandle.close() }
            runCatching { opened.release() }
            return false
        }
        record = opened
        echo = aecHandle
        noise = nsHandle
        _running.value = true
        true
    }

    override fun stop() = synchronized(lock) {
        _running.value = false
        record?.let { opened ->
            runCatching { opened.stop() }
            runCatching { opened.release() }
        }
        record = null
        // Effects must be released before the session goes away, or the audio server keeps them.
        echo?.let { runCatching { it.close() } }
        noise?.let { runCatching { it.close() } }
        echo = null
        noise = null
        effectsValue = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
        Unit
    }

    override fun read(pcm: ShortArray): Int {
        val opened = synchronized(lock) { record } ?: return 0
        // READ_BLOCKING on a running AudioRecord returns once it has frames or the device is gone.
        val read = runCatching { opened.read(pcm) }.getOrDefault(-1)
        return if (read > 0) read else 0
    }

    private companion object {
        const val BUFFER_FRAMES = 4
    }
}

/** Convenience: the production wiring the panel uses. */
fun duplexFrameSource(
    config: DuplexConfig = DuplexConfig.DEFAULT,
): FrameSource = AudioRecordFrames(config)
