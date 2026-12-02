package dev.pocketagent.appui.voice

import android.content.Context
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.appui.ui.CallController
import dev.pocketagent.voice.AudioRecordFrames
import dev.pocketagent.voice.DuplexConfig
import dev.pocketagent.voice.FrameSource
import dev.pocketagent.voice.VoiceConversation
import dev.pocketagent.voice.VoiceInput
import dev.pocketagent.voice.TtsInput
import kotlinx.coroutines.CoroutineScope

/**
 * The real call controller, assembled from the parts `:voice` provides.
 *
 * One place, because the wiring is the feature: every seam here is already tested on its own, and what
 * can go wrong is a part being given to the wrong collaborator. `Chat.kt` asks for a controller and
 * gets a running one; it never learns which recognizer or speaker it is holding.
 *
 * [make] returns null when the call cannot be real — a fake session, or `fake` extra in a preview
 * build — and the caller falls back to [dev.pocketagent.appui.ui.FakeCallController]. That is the only
 * place the fake is still reachable from a real path.
 */
object RealCallFactory {

    /**
     * A controller already holding the microphone, or null when this is not a real session.
     *
     * The caller owns the microphone lease: it was taken before the service started, and giving it back
     * is the panel's job on every exit. This function only *uses* the device.
     */
    fun make(
        context: Context,
        scope: CoroutineScope,
        session: dev.pocketagent.agent.AgentSession,
    ): CallController? {
        // A fake session has no engine behind it: a real controller would speak into nothing.
        if (session !is EngineSession) return null
        val app = context.applicationContext
        val config = DuplexConfig.DEFAULT
        val source = audioSource(app, config)
        // One recognizer for both paths on purpose: `VoiceInput.transcribe` reads the settings, builds
        // the router and closes it per call, and the offline engine is already a singleton. A second
        // instance would only duplicate the object, not the work — and two of them would each read the
        // settings at a different moment, so a settings change mid-call could route one path and not
        // the other.
        val asr = VoiceInput(app)
        val conversation = VoiceConversation(
            config = config,
            source = source,
            asr = asr,
            tts = TtsInput(app, forCall = true),
            onUserSaid = { text ->
                // What the user said *is* the task: the same path the text field uses. Noise and echo are not (U12).
                val replies = session.rows.filterIsInstance<dev.pocketagent.agent.Row.Assistant>().takeLast(3).map { it.text }
                if (!isCallNoise(text, replies)) session.send(text)
                null
            },
        )
        return RealCallController(
            scope = scope,
            session = session,
            conversation = conversation,
            frames = DriverFor(source, config),
            asr = asr,
        )
    }

    /** The microphone, or a source that reports "no microphone" rather than throwing. */
    private fun audioSource(context: Context, config: DuplexConfig): FrameSource =
        AudioRecordFrames(config)

    /**
     * `:voice`'s [FrameSource] behind the controller's restartable driver.
     *
     * The controller needs to stop and reopen the microphone (mute is a real stop), which
     * `FrameSource`'s blocking `read` cannot express on its own — so the two shapes are joined here
     * instead of being given a second implementation of the microphone.
     */
    private class DriverFor(
        private val source: FrameSource,
        private val config: DuplexConfig,
    ) : FrameSourceDriver {
        @Volatile private var opened = false

        override fun start(): Boolean {
            val started = source.start()
            opened = started
            return started
        }

        override val exhausted: Boolean
            get() = !opened && !source.running.value

        override fun read(pcm: ShortArray): Int {
            val read = source.read(pcm)
            return if (read > 0) read else 0
        }

        override fun stop() {
            opened = false
            source.stop()
        }
    }
}
