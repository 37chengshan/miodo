package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ElementCollectRangeControlTest {

    private class FakeRangeNode(
        override val path: String,
        override val viewId: String? = null,
        override val className: String? = null,
        override val role: ElementRole = ElementRole.OTHER,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hint: String? = null,
        override val visible: Boolean = true,
        override val bounds: Bounds? = Bounds(60, 900, 1020, 1040),
        override val clickable: Boolean = false,
        override val editable: Boolean = false,
        override val scrollable: Boolean = false,
        override val enabled: Boolean = true,
        override val focused: Boolean = false,
        override val password: Boolean = false,
        override val credential: Boolean = false,
        override val state: ControlState = ControlState.NONE,
        override val chatEvidence: String? = null,
        override val rangeControl: Boolean = false,
        override val depth: Int = 0,
        override val pkg: String = "com.android.settings",
        private val inner: List<FakeRangeNode> = emptyList(),
    ) : ScreenNode {
        override val childCount: Int get() = inner.size
        override val children: Sequence<ScreenNode> get() = inner.asSequence()
    }

    @Test
    fun unlabeledNonClickableRangeSliderSurvivesCollectionWithRangeControlFlag() {
        // Red before: a custom Material Slider / SeekBar with clickable=false and empty stateDescription was dropped
        // as STRUCTURAL / NO_LABEL_NOT_ACTIONABLE, or lacked Element.rangeControl = true for ReadOnlyTaskPolicy.
        val root = FakeRangeNode(
            path = "0",
            className = "android.widget.FrameLayout",
            inner = listOf(
                FakeRangeNode(
                    path = "0.2",
                    viewId = "com.android.settings:id/font_scale_slider",
                    className = "com.google.android.material.slider.Slider",
                    clickable = false,
                    rangeControl = true,
                ),
            ),
        )

        val result = ElementCollect.collect(root, windowId = 9, ownPackage = "dev.pocketagent.appui", record = true)
        assertEquals(1, result.elements.size)
        val el = result.elements.single()
        assertEquals("com.android.settings:id/font_scale_slider", el.ref)
        assertTrue("rangeControl must propagate to Element", el.rangeControl)
        assertTrue("range slider must be marked actionable so hit-testing sees it", el.actionable)

        val nodeOutcome = result.nodes.first { it.viewId == "com.android.settings:id/font_scale_slider" }.outcome
        assertEquals(Outcome.Kept("com.android.settings:id/font_scale_slider", KeptBecause.ANONYMOUS_INTERACTIVE), nodeOutcome)
    }
}
