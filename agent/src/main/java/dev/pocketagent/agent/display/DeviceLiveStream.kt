package dev.pocketagent.agent.display

import android.view.Surface
import dev.pocketagent.agent.LiveStream
import dev.pocketagent.m0c.display.LiveVideoChannel

/**
 * Makes the device layer's [LiveVideoChannel] visible to the UI as [LiveStream].
 *
 * The two types describe the same thing from opposite sides: the device layer must not depend on the
 * agent module (it is shared with the shell code), and the UI contract must not expose a decoder. This
 * adapter is the only place that knows both, so it also owns the rule that a stream which ended must
 * look ended to the UI even if a frame is still in flight.
 */
class DeviceLiveStream(
    private val channel: LiveVideoChannel,
    /**
     * M01b: the owner's frame rate, forwarded to the helper so the encoder actually changes.
     *
     * The UI already calls [setFps] whenever the preference changes; the channel clamps it for its own bookkeeping,
     * and this callback puts the same value on the command channel. Defaulted so test/preview hops need no helper.
     */
    private val onFps: (Int) -> Unit = {},
) : LiveStream {

    override val width: Int get() = channel.width
    override val height: Int get() = channel.height

    override fun attach(surface: Surface) = channel.attach(surface)

    override fun detach(surface: Surface) = channel.detach(surface)

    override fun setFps(fps: Int) {
        channel.setFps(fps)
        onFps(fps)
    }

    /** True while a picture can be drawn; the session clears the flow when this turns false. */
    val drawing: Boolean get() = channel.drawing

    val isStopped: Boolean get() = channel.isStopped

    /** Terminal: used when the run ends, the screen becomes sensitive or the helper dies. */
    fun stop() = channel.stop()
}
