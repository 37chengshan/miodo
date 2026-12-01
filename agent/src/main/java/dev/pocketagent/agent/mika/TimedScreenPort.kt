package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot

/**
 * Logs how long each port call takes (tt 11-30: a JD step cost a flat ~8 s and nobody could say where). One line per
 * call over [floorMs], so a run's log shows which phase — read, capture, tap, settle — the time went to.
 */
internal class TimedScreenPort(
    private val inner: ScreenPort,
    private val log: (String) -> Unit,
    private val floorMs: Long = 200L,
) : ScreenPort by inner {
    private suspend fun <T> timed(name: String, block: suspend () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            val ms = (System.nanoTime() - start) / 1_000_000L
            if (ms >= floorMs) log("port-time call=$name ms=$ms")
        }
    }

    override suspend fun snapshot(): ScreenSnapshot = timed("snapshot") { inner.snapshot() }
    override suspend fun peek(): ScreenSnapshot = timed("peek") { inner.peek() }
    override suspend fun screenshotPng(): ByteArray? = timed("screenshot") { inner.screenshotPng() }
    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = timed("tapRef") { inner.tapRef(ref, snapshotId) }
    override suspend fun tapXY(x: Int, y: Int): ActionResult = timed("tapXY") { inner.tapXY(x, y) }
    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult =
        timed("typeText") { inner.typeText(ref, snapshotId, text) }
    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult =
        timed("scroll") { inner.scroll(ref, snapshotId, down) }
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = timed("openApp") { inner.openApp(packageName, cold) }
    override suspend fun waitStable(timeoutMs: Long): Boolean = timed("waitStable($timeoutMs)") { inner.waitStable(timeoutMs) }
    override suspend fun awaitChange(timeoutMs: Long): Boolean = timed("awaitChange($timeoutMs)") { inner.awaitChange(timeoutMs) }
    override suspend fun checkScreen(): com.wangzan101.mika.core.uistate.ScreenCheck? = timed("checkScreen") { inner.checkScreen() }
    override suspend fun frameGrid(): com.wangzan101.mika.core.visual.FrameGrid? = timed("frameGrid") { inner.frameGrid() }
}
