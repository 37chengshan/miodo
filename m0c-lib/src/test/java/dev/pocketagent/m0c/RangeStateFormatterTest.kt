package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeStateFormatterTest {

    private class FakeNode(
        override val path: String,
        override val viewId: String? = null,
        override val className: String? = null,
        override val role: ElementRole = ElementRole.OTHER,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hint: String? = null,
        override val visible: Boolean = true,
        override val bounds: Bounds? = Bounds(40, 200, 1040, 320),
        override val clickable: Boolean = false,
        override val editable: Boolean = false,
        override val scrollable: Boolean = false,
        override val enabled: Boolean = true,
        override val focused: Boolean = false,
        override val password: Boolean = false,
        override val credential: Boolean = false,
        override val state: ControlState = ControlState.NONE,
        override val chatEvidence: String? = null,
        override val depth: Int = 0,
        override val pkg: String = "com.android.settings",
        private val inner: List<FakeNode> = emptyList(),
    ) : ScreenNode {
        override val childCount: Int get() = inner.size
        override val children: Sequence<ScreenNode> get() = inner.asSequence()
    }

    @Test
    fun androidSevenStepFontSizeSeekBarUsesExplicitOneBasedIndex() {
        // Android Font size SeekBar: 0-based min=0, max=6, Default is index 1 -> 2/7 (1-based from left).
        assertEquals(
            "Default (2/7, 1-based)",
            RangeStateFormatter.format(
                rangeType = RangeStateFormatter.RANGE_TYPE_INT,
                min = 0f,
                max = 6f,
                current = 1f,
                existingStateDescription = "Default",
            ),
        )
        assertEquals(
            "Small (1/7, 1-based)",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 6f, 0f, "Small"),
        )
        assertEquals(
            "Largest (7/7, 1-based)",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 6f, 6f, "Largest"),
        )
        assertEquals(
            "level 2/7 (1-based)",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 6f, 1f, null),
        )
    }

    @Test
    fun longExistingStateDescriptionKeepsOneBasedSuffixWithinControlStateLimit() {
        val formatted = RangeStateFormatter.format(
            rangeType = RangeStateFormatter.RANGE_TYPE_INT,
            min = 0f,
            max = 6f,
            current = 1f,
            existingStateDescription = "Very long custom accessibility slider label text",
        )!!
        assertTrue("must stay <= 40 chars: $formatted (${formatted.length})", formatted.length <= 40)
        assertTrue("must preserve 1-based step count: $formatted", formatted.endsWith("(2/7, 1-based)"))
    }

    @Test
    fun existingRatioIsNotDuplicatedAndLargeRangeFormatsPercent() {
        assertEquals(
            "Default 2/7",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 6f, 1f, "Default 2/7"),
        )
        assertEquals(
            "50/100 (50%)",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 100f, 50f, null),
        )
        assertEquals(
            "Brightness (60%)",
            RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_PERCENT, 0f, 100f, 60f, "Brightness"),
        )
        assertNull(RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 6f, 6f, 6f, null))
        assertEquals("Keep", RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, Float.NaN, 6f, 1f, "Keep"))
    }

    @Test
    fun elementCollectPreservesNonClickableSeekBarCarryingRangeStateDescription() {
        val sliderState = RangeStateFormatter.format(RangeStateFormatter.RANGE_TYPE_INT, 0f, 6f, 1f, "Default")!!
        val root = FakeNode(
            path = "0",
            className = "android.widget.LinearLayout",
            inner = listOf(
                FakeNode(
                    path = "0.0",
                    viewId = "com.android.settings:id/seek_bar",
                    className = "android.widget.SeekBar",
                    clickable = false,
                    scrollable = false,
                    state = ControlState(description = sliderState),
                ),
                FakeNode(
                    path = "0.1",
                    viewId = "com.android.settings:id/empty_spacer",
                    className = "android.view.View",
                    clickable = false,
                    scrollable = false,
                    state = ControlState.NONE,
                ),
            ),
        )

        val result = ElementCollect.collect(root, windowId = 7, ownPackage = "dev.pocketagent.appui", record = true)
        assertEquals(1, result.elements.size)
        val slider = result.elements.single()
        assertEquals("com.android.settings:id/seek_bar", slider.ref)
        assertEquals("Default (2/7, 1-based)", slider.label)
        assertEquals("Default (2/7, 1-based)", slider.stateDescription)

        val spacerOutcome = result.nodes.first { it.viewId == "com.android.settings:id/empty_spacer" }.outcome
        assertEquals(Outcome.Dropped(DropReason.NO_LABEL_NOT_ACTIONABLE), spacerOutcome)
    }
}
