package dev.pocketagent.appui.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import dev.pocketagent.voice.AsrError
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.Recorders
import dev.pocketagent.voice.VoiceInput
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exclusive press-and-hold voice recorder exposed to M6 (`VoiceHold` overlay).
 */
class VoiceHoldRecorder(
    private val context: Context,
    private val scope: CoroutineScope,
    private val micOwner: MicOwner = MicOwner.shared,
    private val feature: MicOwner.Feature = MicOwner.Feature.Bar,
    private val recorderFactory: () -> Recorder? = { Recorders.create() },
    private val transcribe: suspend (ShortArray) -> String = { pcm ->
        VoiceInput(context.applicationContext).transcribe(pcm).text
    },
    private val hasPermission: () -> Boolean = {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
    private val blockingDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxHoldMs: Long = MAX_HOLD_MS,
) {
    sealed interface State {
        data object Idle : State
        data class Recording(val elapsedMs: Long, val level: Float) : State
        data object Transcribing : State
        data class Done(val text: String, val sampleCount: Int) : State
        data class Failed(val reason: FailureReason, val message: String? = null) : State
    }

    enum class FailureReason {
        NoPermission,
        MicrophoneBusy,
        DeviceUnavailable,
        EmptyAudio,
        AsrFailed,
    }

    private val lock = Any()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    private var activeLease: MicOwner.Lease? = null
    private var activeRecorder: Recorder? = null
    private val jobs = mutableListOf<Job>()
    private var timeoutJob: Job? = null

    val currentMicOwner: MicOwner.Feature? get() = micOwner.current

    val micHeld: Boolean get() = synchronized(lock) { activeLease != null }

    fun canStart(): Boolean = synchronized(lock) {
        activeLease == null && micOwner.availableTo(feature)
    }

    /** Non-destructive snapshot of the active recording for live streaming transcription. */
    fun snapshot(maxSamples: Int = Int.MAX_VALUE): ShortArray {
        val recorder = synchronized(lock) { activeRecorder } ?: return ShortArray(0)
        return runCatching { recorder.snapshot(maxSamples) }.getOrDefault(ShortArray(0))
    }

    fun start(): Boolean {
        synchronized(lock) {
            if (activeLease != null) return true
            if (!runCatching { hasPermission() }.getOrDefault(false)) {
                _state.value = State.Failed(FailureReason.NoPermission)
                return false
            }
            val lease = micOwner.acquire(feature)
            if (lease == null) {
                _state.value = State.Failed(FailureReason.MicrophoneBusy)
                return false
            }
            val recorder = runCatching { recorderFactory() }.getOrNull()
            if (recorder == null || !runCatching { recorder.start() }.getOrDefault(false)) {
                runCatching { recorder?.cancel() }
                micOwner.release(lease)
                _state.value = State.Failed(FailureReason.DeviceUnavailable)
                return false
            }
            activeLease = lease
            activeRecorder = recorder
            _level.value = 0f
            _elapsedMs.value = 0L
            _state.value = State.Recording(0L, 0f)

            jobs += scope.launch {
                recorder.elapsedMs.collect { ms ->
                    _elapsedMs.value = ms
                    if (_state.value is State.Recording) {
                        _state.value = State.Recording(ms, recorder.level.value)
                    }
                }
            }
            jobs += scope.launch {
                recorder.level.collect { lvl ->
                    _level.value = lvl
                    if (_state.value is State.Recording) {
                        _state.value = State.Recording(_elapsedMs.value, lvl)
                    }
                }
            }
            timeoutJob = scope.launch {
                delay(maxHoldMs) // clock: max hold duration guard
                if (synchronized(lock) { activeRecorder === recorder }) {
                    stopAndTranscribe()
                }
            }
            return true
        }
    }

    suspend fun stopAndTranscribe(): Result<String> {
        val callerJob = kotlin.coroutines.coroutineContext[Job]
        val (lease, recorder) = synchronized(lock) {
            val l = activeLease
            val r = activeRecorder
            activeLease = null
            activeRecorder = null
            jobs.forEach { it.cancel() }
            jobs.clear()
            if (timeoutJob != null && timeoutJob !== callerJob) {
                timeoutJob?.cancel()
            }
            timeoutJob = null
            l to r
        }
        if (recorder == null || lease == null) {
            return Result.failure(IllegalStateException("not recording"))
        }
        _state.value = State.Transcribing
        _level.value = 0f
        val pcm = try {
            withContext(blockingDispatcher) { recorder.stop() }
        } finally {
            micOwner.release(lease)
        }
        if (pcm.isEmpty()) {
            _state.value = State.Failed(FailureReason.EmptyAudio)
            return Result.failure(IllegalStateException("empty audio"))
        }
        return try {
            val text = withContext(blockingDispatcher) { transcribe(pcm) }.trim()
            if (text.isEmpty()) {
                _state.value = State.Failed(FailureReason.EmptyAudio)
                Result.failure(IllegalStateException("empty transcript"))
            } else {
                _state.value = State.Done(text, pcm.size)
                Result.success(text)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            _state.value = State.Failed(FailureReason.AsrFailed, (t as? AsrError)?.message ?: t.message)
            Result.failure(t)
        }
    }

    fun cancel() {
        val (lease, recorder) = synchronized(lock) {
            val l = activeLease
            val r = activeRecorder
            activeLease = null
            activeRecorder = null
            jobs.forEach { it.cancel() }
            jobs.clear()
            timeoutJob?.cancel()
            timeoutJob = null
            l to r
        }
        _level.value = 0f
        _elapsedMs.value = 0L
        _state.value = State.Idle
        if (recorder != null) {
            scope.launch(blockingDispatcher) {
                runCatching { recorder.cancel() }
                micOwner.release(lease)
            }
        } else {
            micOwner.release(lease)
        }
    }

    fun reset() {
        synchronized(lock) {
            if (activeLease == null && _state.value !is State.Recording && _state.value !is State.Transcribing) {
                _state.value = State.Idle
                _level.value = 0f
                _elapsedMs.value = 0L
            }
        }
    }

    fun release() = cancel()

    companion object {
        const val MAX_HOLD_MS = 60_000L
    }
}
