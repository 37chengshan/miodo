package dev.pocketagent.appui.voice

import android.content.Context
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.appui.ui.CallController
import dev.pocketagent.voice.AudioRecordFrames
import dev.pocketagent.voice.DuplexConfig
import dev.pocketagent.voice.FrameSource
import dev.pocketagent.voice.StreamingTranscriber
import dev.pocketagent.voice.TtsInput
import dev.pocketagent.voice.VoiceConversation
import dev.pocketagent.voice.VoiceInput
import kotlinx.coroutines.CoroutineScope

/**
 * The real call controller, assembled from the parts `:voice` provides.
 */
object RealCallFactory {

    fun make(
        context: Context,
        scope: CoroutineScope,
        session: dev.pocketagent.agent.AgentSession,
    ): CallController? {
        if (session !is EngineSession) return null
        val app = context.applicationContext
        val config = DuplexConfig.DEFAULT
        val source = audioSource(app, config)
        val asr = VoiceInput(app)
        val conversation = VoiceConversation(
            config = config,
            source = source,
            asr = asr,
            tts = TtsInput(app, forCall = true),
            onUserSaid = { text ->
                // What the user said *is* the task: the same path the text field uses. Noise and echo are not (U12),
                // and only what survives that filter may steer a busy run or start one.
                val replies = session.rows.filterIsInstance<dev.pocketagent.agent.Row.Assistant>().takeLast(3).map { it.text }
                if (!isCallNoise(text, replies)) {
                    if (session.state.value.busy) {
                        if (!session.steer(text)) {
                            session.send(text)
                        }
                    } else {
                        session.send(text)
                    }
                }
                null
            },
        )
        return RealCallController(
            scope = scope,
            session = session,
            conversation = conversation,
            frames = DriverFor(source, config),
            asr = asr,
            streamingTranscriber = StreamingTranscriber.forContext(app, scope),
        )
    }

    private fun audioSource(context: Context, config: DuplexConfig): FrameSource =
        AudioRecordFrames(config)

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
