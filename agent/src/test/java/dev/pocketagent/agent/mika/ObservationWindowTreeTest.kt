package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LANE OBS / Gap #3: `ScreenSnapshot.windows` (`UiWindowTree`) built from [Observation] powers `phone_extract`
 * (text/list/form), `phone_dialog`, `phone_query`, and `phone_find` without editing `GateScreenPort.toElement`.
 */
class ObservationWindowTreeTest {

    private val display = 7

    private fun port(obs: () -> Observation): GateScreenPort {
        val clock = object : Clock {
            override fun now(): Long = 1_000L
            override fun elapsedRealtime(): Long = 1_000L
        }
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "ok",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = obs()
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult = InputPreparationResult.Ready(
                    object : InputPreparation {
                        override val description: String = "test"
                    },
                )

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "test")
                }
            },
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
        return GateScreenPort(
            engine = engine,
            displayId = display,
            packageName = "com.android.settings",
            runId = "run-tree",
            clock = { 1_000L },
            observe = obs,
            latestStamp = { null },
        )
    }

    private fun listAndFormObservation(): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = 1L,
        displayId = display,
        windows = listOf(
            Window(
                pkg = "com.android.settings",
                type = WindowType.APPLICATION,
                windowId = 10,
                activity = "com.android.settings/.Settings",
                displayId = display,
            ),
        ),
        elements = listOf(
            // Scrollable list container wrapping two rows.
            Element(
                ref = "com.android.settings:id/recycler_view",
                role = ElementRole.LIST_ITEM,
                label = null,
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(0, 200, 1080, 1800),
                actionable = false,
                scrollable = true,
                displayId = display,
            ),
            Element(
                ref = "path:10:0.0",
                role = ElementRole.OTHER,
                label = "Network & internet",
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(0, 200, 1080, 400),
                actionable = true,
                displayId = display,
            ),
            Element(
                ref = "android:id/title",
                role = ElementRole.TEXT,
                label = "Network & internet",
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(80, 240, 600, 340),
                actionable = false,
                displayId = display,
            ),
            Element(
                ref = "path:10:0.1",
                role = ElementRole.OTHER,
                label = "About emulated device",
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(0, 400, 1080, 600),
                actionable = true,
                displayId = display,
            ),
            // Form input field with hint & resourceId.
            Element(
                ref = "com.android.settings:id/search_src_text",
                role = ElementRole.EDIT_TEXT,
                label = "Search settings",
                value = "wifi",
                hint = "Search settings",
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(40, 40, 1040, 160),
                actionable = true,
                focused = true,
                displayId = display,
            ),
            // Credential field: must never expose text in UiTreeNode.
            Element(
                ref = "com.android.settings:id/pin_entry",
                role = ElementRole.EDIT_TEXT,
                label = "1234",
                value = "1234",
                pkg = "com.android.settings",
                windowId = 10,
                bounds = Bounds(40, 1820, 1040, 1940),
                actionable = true,
                sensitiveField = true,
                displayId = display,
            ),
        ),
    )

    @Test
    fun phoneExtractReturnsListFormAndTextItemsFromWindowTree() = runBlocking {
        // Red-before: `GateScreenPort.render` left `ScreenSnapshot.windows = emptyList()`, so `phone_extract`
        // (text/list/form) always returned `items: [], count: 0`.
        val dispatcher = toolDispatcher(port { listAndFormObservation() })

        val listRes = dispatcher.executeRead(Part.ToolCall("c1", "phone_extract", """{"mode":"list"}"""))
        assertEquals(JsonPrimitive(true), listRes.content["ok"])
        val listCount = (listRes.content["count"] as? JsonPrimitive)?.intOrNull ?: 0
        assertEquals("scrollable container has two row children: ${listRes.content}", 2, listCount)
        assertTrue("row text preserved: ${listRes.content}", "Network & internet" in listRes.content.toString())
        assertTrue("second row preserved: ${listRes.content}", "About emulated device" in listRes.content.toString())

        val formRes = dispatcher.executeRead(Part.ToolCall("c2", "phone_extract", """{"mode":"form"}"""))
        assertEquals(JsonPrimitive(true), formRes.content["ok"])
        val formItems = formRes.content["items"] as JsonArray
        assertEquals("two editable fields found: $formItems", 2, formItems.size)
        assertTrue("non-secret field carries value and resourceId: $formItems", "wifi" in formItems.toString())
        assertTrue("resourceId preserved: $formItems", "search_src_text" in formItems.toString())
        assertFalse("credential field value must never leak: $formItems", "1234" in formItems.toString())

        val textRes = dispatcher.executeRead(Part.ToolCall("c3", "phone_extract", """{"mode":"text"}"""))
        assertEquals(JsonPrimitive(true), textRes.content["ok"])
        assertTrue("text mode returns visible labels: ${textRes.content}", "About emulated device" in textRes.content.toString())
        assertFalse("secret text never appears in text mode", "1234" in textRes.content.toString())
    }

    @Test
    fun phoneQueryMatchesByResourceIdAndPropagatesActionRefFromClickableParent() = runBlocking {
        // Red-before: `GateScreenPort.toElement` hardcoded `resourceId = null` and `windows` was empty, so
        // `phone_query(resourceId=...)` always returned `total: 0`.
        val dispatcher = toolDispatcher(port { listAndFormObservation() })

        val byResId = dispatcher.executeRead(
            Part.ToolCall("q1", "phone_query", """{"resourceId":"search_src_text"}"""),
        )
        assertEquals(JsonPrimitive(true), byResId.content["ok"])
        assertEquals("query by resourceId must find search box: ${byResId.content}", 1, (byResId.content["total"] as? JsonPrimitive)?.intOrNull)

        val byText = dispatcher.executeRead(
            Part.ToolCall("q2", "phone_query", """{"text":"Network & internet","role":"text"}"""),
        )
        assertEquals(JsonPrimitive(true), byText.content["ok"])
        assertTrue("child TextView inherits clickable row actionRef: ${byText.content}", "\"actionRef\":\"@e" in byText.content.toString())
    }

    @Test
    fun phoneDialogDetectsTopSystemDialogAndListsItsButtons() = runBlocking {
        // Red-before: with `ScreenSnapshot.windows = emptyList()`, `phone_dialog` always returned `found: false`.
        val dialogObs = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = display,
            windows = listOf(
                Window("com.android.settings", WindowType.APPLICATION, windowId = 10, displayId = display),
                Window("com.android.permissioncontroller", WindowType.SYSTEM, windowId = 20, displayId = display),
            ),
            elements = listOf(
                Element(
                    ref = "android:id/message",
                    role = ElementRole.TEXT,
                    label = "Allow notifications?",
                    pkg = "com.android.permissioncontroller",
                    windowId = 20,
                    bounds = Bounds(100, 800, 980, 1000),
                    actionable = false,
                    displayId = display,
                ),
                Element(
                    ref = "com.android.permissioncontroller:id/permission_allow_button",
                    role = ElementRole.BUTTON,
                    label = "Allow",
                    pkg = "com.android.permissioncontroller",
                    windowId = 20,
                    bounds = Bounds(100, 1020, 980, 1140),
                    actionable = true,
                    displayId = display,
                ),
            ),
        )
        val p = port { dialogObs }
        val snap = p.snapshot()
        assertEquals("two windows in tree", 2, snap.windows.size)
        val top = snap.windows.maxBy { it.layer }
        assertEquals("system", top.type)
        assertTrue("top system dialog window is active", top.active)
        assertTrue("dialog contains Allow button with alias ref", top.nodes.any { it.text == "Allow" && it.clickable && it.ref?.startsWith("@e") == true })
    }

    @Test
    fun blockedAppProducesEmptyWindowTree() = runBlocking {
        val blocked = listAndFormObservation().copy(blockedApp = true)
        val snap = port { blocked }.snapshot()
        assertTrue("blocked app must never expose window tree", snap.windows.isEmpty())
    }
}
