package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplayFailure
import dev.pocketagent.m0c.display.DisplayLaunch
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.LaunchComponent
import dev.pocketagent.m0c.display.ShellSession
import dev.pocketagent.m0c.display.ShellTransport
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayRefusal
import dev.pocketagent.m0c.display.TaskDisplayStart
import dev.pocketagent.m0c.display.TaskMoveDirection
import dev.pocketagent.m0c.display.TaskMoveDirection.ToForeground
import dev.pocketagent.m0c.display.VirtualDisplayDevice
import dev.pocketagent.m0c.display.VirtualDisplayLease
import dev.pocketagent.m0c.display.DisplayAppTask
import dev.pocketagent.m0c.display.DisplayTaskMove
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-PROD-A item 4: the production display, as a sequence of decisions.
 *
 * The device, the registration and the transport are all fakes here; what these tests prove is the
 * *order and the fallbacks* — the display exists before anything is launched onto it, Foreground never
 * creates one, Auto still runs when there is none and says so, VirtualOnly does not, and every ending
 * releases exactly once.
 */
class TaskDisplayTest {

    private val spec = DisplaySpec(1080, 2400, 420)

    private class FakeTransport : ShellTransport {
        override fun exec(command: String, timeoutMs: Int): String = ""
        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
        override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
        override fun open(command: String, timeoutMs: Int): ShellSession = error("not used")
    }

    /** Records every device call, and can fail creation on demand. */
    private class FakeDevice(var failure: DisplayFailure? = null) : VirtualDisplayDevice {
        val created = mutableListOf<Pair<DebugConnectionId, DisplaySpec>>()
        val closed = mutableListOf<VirtualDisplayLease>()

        override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation {
            created += connection to spec
            val reason = failure
            if (reason != null) return DisplayCreation.Unavailable(reason)
            return DisplayCreation.Created(VirtualDisplayLease(7, "lease-7", connection))
        }

        override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch =
            DisplayLaunch.Visible(DisplayAppTask(1, component.packageName))

        override suspend fun moveTask(
            lease: VirtualDisplayLease,
            task: DisplayAppTask,
            direction: TaskMoveDirection,
        ): DisplayTaskMove = DisplayTaskMove.Refused

        override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? = null

        override suspend fun close(lease: VirtualDisplayLease) {
            closed += lease
        }
    }

    private class Harness(
        mode: DisplayMode,
        var transport: ShellTransport? = FakeTransport(),
        val device: FakeDevice = FakeDevice(),
        val registerResult: Boolean = true,
    ) {
        var arms = 0
        val registered = mutableListOf<Triple<Int, String, ShellTransport>>()
        val unregistered = mutableListOf<Pair<Int, String>>()

        val display = TaskDisplay(
            mode = mode,
            armTransport = { arms++; true },
            currentTransport = { transport },
            newDevice = { device },
            register = { id, lease, t -> registered += Triple(id, lease, t); registerResult },
            unregister = { id, lease -> unregistered += id to lease },
            spec = DisplaySpec(1080, 2400, 420),
        )
    }

    @Test
    fun foregroundNeverCreatesADisplay() = runBlocking {
        val h = Harness(DisplayMode.Foreground)
        val started = h.display.start()
        assertTrue(started is TaskDisplayStart.OnMain)
        assertEquals("Foreground must not touch the shell", 0, h.arms)
        assertTrue("and must not create a display", h.device.created.isEmpty())
    }

    @Test
    fun autoCreatesRegistersAndHandsBackARelease() = runBlocking {
        val h = Harness(DisplayMode.Auto)
        val started = h.display.start()
        assertTrue("a working shell gives a display", started is TaskDisplayStart.OnVirtual)
        val onVirtual = started as TaskDisplayStart.OnVirtual
        assertEquals(7, onVirtual.lease.displayId)
        assertEquals("the display is registered before the task runs", 1, h.registered.size)
        assertEquals("with the transport that created it", h.transport, h.registered.single().third)
        onVirtual.release()
        assertEquals("the release unregisters", listOf(7 to "lease-7"), h.unregistered)
        assertEquals("and closes the lease", 1, h.device.closed.size)
    }

    @Test
    fun theReleaseIsIdempotent() = runBlocking {
        val h = Harness(DisplayMode.Auto)
        val onVirtual = h.display.start() as TaskDisplayStart.OnVirtual
        onVirtual.release()
        onVirtual.release()
        onVirtual.release()
        assertEquals("a task can end through several paths; the display is released once", 1, h.device.closed.size)
        assertEquals(1, h.unregistered.size)
    }

    @Test
    fun autoArmsOnceWhenNoShellIsArmedYet() = runBlocking {
        val h = Harness(DisplayMode.Auto, transport = null)
        h.transport = null
        val started = h.display.start()
        assertEquals("arming is tried once by the display itself", 1, h.arms)
        // The fake arm does not install a shell, so this is the no-transport path.
        assertTrue(started is TaskDisplayStart.FellBackToMain)
        assertEquals(TaskDisplayRefusal.NO_TRANSPORT, (started as TaskDisplayStart.FellBackToMain).reason)
    }

    @Test
    fun autoFallsBackWithAReasonWhenThereIsNoShell() = runBlocking {
        val h = Harness(DisplayMode.Auto, transport = null)
        val started = h.display.start()
        assertEquals(
            "Auto keeps the task alive and names why",
            TaskDisplayRefusal.NO_TRANSPORT,
            (started as TaskDisplayStart.FellBackToMain).reason,
        )
        assertTrue("nothing was registered", h.registered.isEmpty())
    }

    @Test
    fun virtualOnlyHandsBackInsteadOfTakingTheOwnersScreen() = runBlocking {
        val h = Harness(DisplayMode.VirtualOnly, transport = null)
        val started = h.display.start()
        assertEquals(
            TaskDisplayRefusal.NO_TRANSPORT,
            (started as TaskDisplayStart.HandedBack).reason,
        )
    }

    @Test
    fun aDisplayThatFailsToBeCreatedFallsBackInAutoAndHandsBackInVirtualOnly() = runBlocking {
        val failed = FakeDevice(DisplayFailure.HELPER_UNSUPPORTED)
        val auto = Harness(DisplayMode.Auto, device = failed)
        assertEquals(
            TaskDisplayRefusal.DISPLAY_FAILED,
            (auto.display.start() as TaskDisplayStart.FellBackToMain).reason,
        )
        val only = Harness(DisplayMode.VirtualOnly, device = FakeDevice(DisplayFailure.DISCONNECTED))
        assertEquals(
            TaskDisplayRefusal.DISPLAY_FAILED,
            (only.display.start() as TaskDisplayStart.HandedBack).reason,
        )
    }

    @Test
    fun aRegistrationRefusalClosesTheLeaseInsteadOfLeavingAHelperRunning() = runBlocking {
        val h = Harness(DisplayMode.Auto, registerResult = false)
        val started = h.display.start()
        assertEquals(
            TaskDisplayRefusal.DISPLAY_FAILED,
            (started as TaskDisplayStart.FellBackToMain).reason,
        )
        assertEquals("a lease nobody can use is closed", 1, h.device.closed.size)
    }

    /** A display whose create fails with [failures] in turn, then works; [tookMs] is how long each try takes. */
    private class FlakyStart(failures: List<DisplayFailure>, tookMs: Long = 300, reap: ((ShellTransport) -> Unit)?) {
        var now = 0L
        val order = mutableListOf<String>()
        private val left = ArrayDeque(failures)
        private val display = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { true },
            currentTransport = { FakeTransport() },
            newDevice = { order += "device"; now += tookMs; FakeDevice(left.removeFirstOrNull()) },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = DisplaySpec(1080, 2400, 420),
            reap = reap?.let { step -> { t -> order += "reap"; step(t) } },
            clock = { now },
        )

        fun start(): TaskDisplayStart = runBlocking { display.start() }
    }

    @Test
    fun aCreateAdbdHungUpOnIsAskedAgainOnceTheLeftoversAreGone() {
        val h = FlakyStart(listOf(DisplayFailure.DISCONNECTED)) {}
        assertTrue(h.start() is TaskDisplayStart.OnVirtual)
        assertEquals(listOf("reap", "device", "reap", "device"), h.order)
    }

    @Test
    fun aCreateIsNotAskedAgainForever() {
        val h = FlakyStart(List(9) { DisplayFailure.DISCONNECTED }) {}
        assertTrue(h.start() is TaskDisplayStart.FellBackToMain)
        assertEquals(3, h.order.count { it == "device" })
    }

    @Test
    fun aCreateIsNotAskedAgainWhenLeftoversMayRemain() {
        val h = FlakyStart(listOf(DisplayFailure.DISCONNECTED)) { error("helpers left: 1") }
        assertTrue(h.start() is TaskDisplayStart.FellBackToMain)
        val unknown = FlakyStart(listOf(DisplayFailure.DISCONNECTED), reap = null)
        assertTrue(unknown.start() is TaskDisplayStart.FellBackToMain)
    }

    @Test
    fun aSilentLinkOrAHelperThatRefusedIsNotAskedAgain() {
        val silent = FlakyStart(listOf(DisplayFailure.DISCONNECTED), tookMs = 20_000) {}
        assertTrue(silent.start() is TaskDisplayStart.FellBackToMain)
        val refused = FlakyStart(listOf(DisplayFailure.HELPER_UNSUPPORTED)) {}
        assertTrue(refused.start() is TaskDisplayStart.FellBackToMain)
    }

    @Test
    fun createIsAttemptedWithTheMainScreensSpec() = runBlocking {
        val h = Harness(DisplayMode.Auto)
        h.display.start()
        assertEquals(
            "the display copies the owner's screen",
            DisplaySpec(1080, 2400, 420),
            h.device.created.single().second,
        )
    }

    @Test
    fun theNoDisplayDecisionIsOneFunctionForBothModes() {
        // The session and the device layer both ask this; a second copy is how VirtualOnly would one
        // day fall back to the owner's screen in one path and not the other.
        assertEquals(
            TaskDisplayStart.HandedBack(TaskDisplayRefusal.NO_TRANSPORT),
            TaskDisplayStart.unavailable(DisplayMode.VirtualOnly, TaskDisplayRefusal.NO_TRANSPORT),
        )
        assertEquals(
            TaskDisplayStart.FellBackToMain(TaskDisplayRefusal.DISPLAY_FAILED),
            TaskDisplayStart.unavailable(DisplayMode.Auto, TaskDisplayRefusal.DISPLAY_FAILED),
        )
        assertEquals(
            "Foreground never creates a display, so it is never 'unavailable' either",
            TaskDisplayStart.FellBackToMain(TaskDisplayRefusal.NO_TRANSPORT),
            TaskDisplayStart.unavailable(DisplayMode.Foreground, TaskDisplayRefusal.NO_TRANSPORT),
        )
    }

    @Test
    fun aSecondStartIsNotAttemptedBecauseTheHarnessIsPerTask() = runBlocking {
        // One TaskDisplay per task is the contract (the service builds a fresh one per run); this pins
        // that a single instance creates once and its release is what ends it, so nothing here can be
        // used to "try again" and leave two helpers behind.
        val h = Harness(DisplayMode.Auto)
        val first = h.display.start() as TaskDisplayStart.OnVirtual
        first.release()
        assertEquals(1, h.device.created.size)
    }
}
