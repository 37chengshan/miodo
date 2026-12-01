package dev.pocketagent.m0c.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayHostCapsuleTest {

    @Test
    fun `CapsuleHostModel and DefaultCapsuleHostBridge dispatch all interactive callbacks`() {
        val model = CapsuleHostModel()
        val bridge: CapsuleHostBridge = DefaultCapsuleHostBridge(model)
        val events = mutableListOf<String>()

        bridge.bindCallbacks(
            object : CapsuleCallbacks {
                override fun onTogglePause() { events += "pause" }
                override fun onStop() { events += "stop" }
                override fun onHandBack() { events += "hand_back" }
                override fun onSelectOption(optionId: String) { events += "option:$optionId" }
                override fun onSendFollowUp(text: String, mode: CapsuleFollowUpMode) {
                    events += "follow:${mode.name}:$text"
                }
                override fun onCaptureScreenshot() { events += "shot" }
            },
        )

        bridge.publish(
            CapsuleHostState(
                phase = CapsulePhase.TAKEOVER,
                taskTitle = "验证登录",
                canHandBack = true,
                handBackLabel = "我处理好了",
                options = listOf(CapsuleOption(id = "retry", label = "重试", primary = true)),
            ),
        )

        assertTrue(model.dispatchHandBack())
        assertTrue(model.dispatchOption("retry"))
        assertFalse(model.dispatchOption("missing"))
        assertFalse(model.dispatchFollowUp("   "))
        assertTrue(model.dispatchFollowUp("  先点确定  ", CapsuleFollowUpMode.STEER))
        model.dispatchCaptureScreenshot()
        model.dispatchTogglePause()
        model.dispatchStop()

        assertEquals(
            listOf(
                "hand_back",
                "option:retry",
                "follow:STEER:先点确定",
                "shot",
                "pause",
                "stop",
            ),
            events,
        )

        bridge.hide()
        assertEquals(CapsulePhase.HIDDEN, bridge.state.value.phase)
    }

    @Test
    fun `OverlayDockMath snaps to nearest horizontal edge and clamps within screen`() {
        assertEquals(DockSide.START, OverlayDockMath.resolveSnapDock(centerX = 200, screenWidth = 1080))
        assertEquals(DockSide.END, OverlayDockMath.resolveSnapDock(centerX = 900, screenWidth = 1080))
        assertEquals(0, OverlayDockMath.snapTargetX(DockSide.START, screenWidth = 1080, viewWidth = 140))
        assertEquals(940, OverlayDockMath.snapTargetX(DockSide.END, screenWidth = 1080, viewWidth = 140))
        assertEquals(0, OverlayDockMath.clampY(-50, viewHeight = 140, screenHeight = 2400))
        assertEquals(2260, OverlayDockMath.clampY(2500, viewHeight = 140, screenHeight = 2400))
    }
}
