/*
 * The JD home page's search bar, as the tree really was, against the collector's rules.
 *
 * The failure this test is written from (loop/evidence/2026-11-27-jd-m6mini, vivo, virtual display): the prompt the
 * model received showed
 *
 *     - (not actionable) other: 搜索栏
 *
 * and nothing else near the search bar; the model answered "the search bar has no ref, so I can't tap it". The
 * `jd-main-uiautomator.xml` dump of the same screen has the whole bar, so the loss was ours. The shapes below are
 * copied from that dump, node for node, with the parts that matter:
 *
 *   - `RelativeLayout` id `bjg`, content-desc `搜索栏`, **not clickable** — the label that survived;
 *   - inside it, `ViewGroup` (no id, no text, no desc) **clickable** — the input area a tap has to land on;
 *   - inside that, a `TextView` whose text is the suggested query `可口可乐330ml24瓶` — the only words the input area has;
 *   - a `Button` desc `扫啊扫`, a `Button` desc `搜索` with a child `TextView` `搜索`, a `Button` desc `拍照购`.
 *
 * The old rule kept only visible nodes that had a resource id, text or an edit role, so the input area (none of the
 * three) was never in the table, and the one row near the bar was the `搜索栏` label, which has no action. The fix is
 * Mika's rule: a visible interactive node is in the table even with no name, speaking for its children's text,
 * description *and hint*.
 */
package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElementCollectJdTest {

    /** One node of the synthesized tree. Everything a rule may read, with sane defaults for "not stated". */
    private class Node(
        override val path: String,
        override val viewId: String? = null,
        override val className: String? = null,
        override val role: ElementRole = ElementRole.OTHER,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hint: String? = null,
        override val visible: Boolean = true,
        override val bounds: Bounds? = Bounds(0, 0, 100, 100),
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
        override val pkg: String = "com.jingdong.app.mall",
        private val inner: List<Node> = emptyList(),
    ) : ScreenNode {
        override val childCount: Int get() = inner.size
        override val children: Sequence<ScreenNode> get() = inner.asSequence()
    }

    /**
     * The search bar, structurally: a frame around the row, the row itself, then the four controls.
     *
     * Paths are the platform's own index chains from the dump, abbreviated to the subtree's root, so a failure message
     * points at the same node a `uiautomator dump` shows.
     */
    private fun jdSearchBar() = Node(
        path = "0",
        className = "android.widget.LinearLayout",
        inner = listOf(
            Node(
                path = "0.3",
                className = "android.widget.RelativeLayout",
                bounds = Bounds(0, 297, 1260, 418),
                inner = listOf(
                    // The label that *did* reach the model: no click, no action, just its words.
                    Node(
                        path = "0.3.0",
                        viewId = "com.jingdong.app.mall:id/bjg",
                        className = "android.widget.RelativeLayout",
                        contentDescription = "搜索栏",
                        bounds = Bounds(0, 297, 1260, 418),
                    ),
                    Node(
                        path = "0.3.0.0.0.0.1",
                        className = "android.view.ViewGroup",
                        bounds = Bounds(27, 297, 1233, 418),
                        // The whole bug: no id, no text, no desc — and the thing to tap.
                        clickable = true,
                        inner = listOf(
                            Node(
                                path = "0.3.0.0.0.0.1.0",
                                className = "android.widget.Button",
                                role = ElementRole.BUTTON,
                                contentDescription = "扫啊扫",
                                bounds = Bounds(34, 297, 155, 418),
                                clickable = true,
                            ),
                            Node(
                                path = "0.3.0.0.0.0.1.1",
                                className = "android.view.ViewGroup",
                                bounds = Bounds(161, 297, 588, 418),
                                clickable = true,
                                inner = listOf(
                                    Node(
                                        path = "0.3.0.0.0.0.1.1.0",
                                        className = "android.widget.TextView",
                                        role = ElementRole.TEXT,
                                        text = "可口可乐330ml24瓶",
                                        contentDescription = "可口可乐330ml24瓶",
                                        bounds = Bounds(161, 329, 575, 386),
                                    ),
                                ),
                            ),
                            Node(
                                path = "0.3.0.0.0.0.1.2",
                                className = "android.widget.Button",
                                role = ElementRole.BUTTON,
                                contentDescription = "拍照购",
                                bounds = Bounds(891, 297, 1012, 418),
                                clickable = true,
                            ),
                            Node(
                                path = "0.3.0.0.0.0.1.3",
                                className = "android.view.ViewGroup",
                                bounds = Bounds(1018, 297, 1220, 418),
                                inner = listOf(
                                    Node(
                                        path = "0.3.0.0.0.0.1.3.0",
                                        className = "android.widget.Button",
                                        role = ElementRole.BUTTON,
                                        contentDescription = "搜索",
                                        bounds = Bounds(1018, 310, 1220, 404),
                                        clickable = true,
                                        inner = listOf(
                                            Node(
                                                path = "0.3.0.0.0.0.1.3.0.0",
                                                className = "android.widget.TextView",
                                                role = ElementRole.TEXT,
                                                text = "搜索",
                                                bounds = Bounds(1072, 330, 1166, 385),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun collect(root: Node, record: Boolean = false) = ElementCollect.collect(
        root = root,
        windowId = 42,
        ownPackage = "dev.pocketagent.appui",
        record = record,
    )

    @Test
    fun theUnnamedSearchInputIsInTheTableAndActionable() {
        val result = collect(jdSearchBar())
        val input = result.elements.singleOrNull { it.label == "可口可乐330ml24瓶" && it.actionable }
        assertNotNull(
            "the clickable input area speaks for its child and is a target; the rows are:\n" +
                result.elements.joinToString("\n") { "  ${it.ref} ${it.role} ${it.label} action=${it.actionable}" },
            input,
        )
        assertEquals("and its ref is the path identity this project resolves", "path:42:0.3.0.0.0.0.1.1", input!!.ref)
        assertEquals(ElementRole.OTHER, input.role)
    }

    @Test
    fun theSearchButtonIsInTheTable() {
        val result = collect(jdSearchBar())
        val button = result.elements.singleOrNull { it.label == "搜索" && it.actionable }
        assertNotNull("the button the model needed is a row of its own", button)
        assertEquals("its own platform desc, not its child's text", "path:42:0.3.0.0.0.0.1.3.0", button!!.ref)
    }

    @Test
    fun theScanAndCameraButtonsAreInTheTable() {
        val labels = collect(jdSearchBar()).elements.filter { it.actionable }.mapNotNull { it.label }
        assertTrue("扫啊扫: $labels", "扫啊扫" in labels)
        assertTrue("拍照购: $labels", "拍照购" in labels)
    }

    @Test
    fun theNonActionableSearchLabelIsNotWhatTheBarIsReducedTo() {
        val result = collect(jdSearchBar())
        val label = result.elements.singleOrNull { it.label == "搜索栏" }
        // It is still a row — it is named, and the model may need to read it — but it is not the bar's only desc,
        // and the actionable rows are there beside it.
        assertTrue("搜索栏 is still readable", label != null)
        assertFalse("and it is not offered as a target", label!!.actionable)
        assertTrue(
            "the table has targets in the bar's own subtree",
            result.elements.count { it.actionable } >= 3,
        )
    }

    @Test
    fun childrenComeBeforeTheirContainer() {
        val result = collect(jdSearchBar())
        // The suggestion and the input area around it both carry the same words; the child's own row is the TEXT one,
        // the container's is the OTHER one that can be tapped. Post-order puts the words first (Portal:121).
        val childAt = result.elements.indexOfFirst { it.label == "可口可乐330ml24瓶" && !it.actionable }
        val containerAt = result.elements.indexOfFirst { it.label == "可口可乐330ml24瓶" && it.actionable }
        assertTrue("both rows are there", childAt >= 0 && containerAt >= 0)
        assertTrue("post-order: a child's row is before the container that borrowed its words", childAt < containerAt)
    }

    @Test
    fun aThinWrapperTakesNoRow() {
        val result = collect(jdSearchBar(), record = true)
        // `0.3` and the seven ViewGroups between it and the row carry nothing: they are wrappers, and their children
        // are already in the table.
        val structural = result.nodes.filter { (it.outcome as? Outcome.Dropped)?.reason == DropReason.STRUCTURAL }
        assertTrue("the wrappers were walked and dropped", structural.isNotEmpty())
        assertTrue(
            "no row stands for a wrapper",
            result.elements.none { it.label == null && !it.actionable && !it.scrollable },
        )
    }

    @Test
    fun aBareViewIdWithNothingToDoIsDroppedRatherThanBecomingANoActionRow() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(path = "0.0", viewId = "com.jingdong.app.mall:id/a0i", bounds = Bounds(0, 0, 10, 10)),
                Node(path = "0.1", className = "android.widget.TextView", role = ElementRole.TEXT, text = "首页"),
            ),
        )
        val result = collect(root, record = true)
        assertEquals("only the text is a row", listOf("首页"), result.elements.map { it.label })
        assertTrue(
            "and the id-only node says why it is not",
            result.nodes.any { it.viewId == "com.jingdong.app.mall:id/a0i" && (it.outcome as? Outcome.Dropped)?.reason == DropReason.NO_LABEL_NOT_ACTIONABLE },
        )
    }

    @Test
    fun anInvisibleNodeAndItsSubtreeAreDropped() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    visible = false,
                    inner = listOf(
                        Node(
                            path = "0.0.0",
                            visible = false,
                            className = "android.widget.TextView",
                            role = ElementRole.TEXT,
                            text = "hidden words",
                        ),
                    ),
                ),
            ),
        )
        val result = collect(root, record = true)
        assertTrue("nothing invisible is a row", result.elements.isEmpty())
        val dropped = result.nodes.first { it.path == "0.0" }
        assertEquals(DropReason.INVISIBLE, (dropped.outcome as? Outcome.Dropped)?.reason)
    }

    @Test
    fun aNodeWithNoAreaIsDropped() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(path = "0.0", className = "android.widget.TextView", role = ElementRole.TEXT, text = "x", bounds = null),
                Node(path = "0.1", className = "android.widget.TextView", role = ElementRole.TEXT, text = "y", bounds = Bounds(0, 0, 3, 3)),
            ),
        )
        val result = collect(root, record = true)
        assertTrue("neither a null nor a 3x3 box is a row", result.elements.isEmpty())
        assertEquals(
            listOf(DropReason.BAD_BOUNDS, DropReason.TOO_SMALL),
            result.nodes.filter { it.path != "0" }.map { (it.outcome as? Outcome.Dropped)?.reason },
        )
    }

    @Test
    fun theSameRowTwiceKeepsTheActionableOne() {
        // The same row drawn twice, as a feed row and its own overlay copy: one cannot be tapped, one can.
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "android.view.ViewGroup",
                    role = ElementRole.TEXT,
                    text = "刚才浏览的",
                    bounds = Bounds(10, 10, 100, 100),
                ),
                Node(
                    path = "0.1",
                    className = "android.view.ViewGroup",
                    role = ElementRole.TEXT,
                    text = "刚才浏览的",
                    bounds = Bounds(10, 10, 100, 100),
                    clickable = true,
                ),
            ),
        )
        val result = collect(root, record = true)
        val row = result.elements.single { it.label == "刚才浏览的" }
        assertTrue("the tap target survived the duplicate rule", row.actionable)
        assertTrue(
            "and the copy that could not be tapped is the one dropped",
            result.nodes.any { it.path == "0.0" && (it.outcome as? Outcome.Dropped)?.reason == DropReason.DUPLICATE },
        )
    }

    @Test
    fun aHintIsEnoughToNameAClickableInput() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = Bounds(0, 0, 500, 100),
                    clickable = true,
                    hint = "搜索商品",
                ),
            ),
        )
        val element = collect(root).elements.single()
        assertEquals("搜索商品", element.label)
        assertEquals("the fact that it was a hint is kept", "搜索商品", element.hint)
        assertTrue(element.actionable)
    }

    @Test
    fun aChildsHintIsEnoughToNameTheContainerAroundIt() {
        // The JD input area's child carries the suggestion as *text*. A search field whose child only has a
        // placeholder is the same shape with the other half of Mika's aggregation: text, description, **hint**.
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = Bounds(0, 0, 600, 100),
                    clickable = true,
                    inner = listOf(
                        Node(
                            path = "0.0.0",
                            className = "android.widget.EditText",
                            role = ElementRole.EDIT_TEXT,
                            editable = true,
                            hint = "搜索商品/品牌",
                            bounds = Bounds(0, 0, 600, 100),
                        ),
                    ),
                ),
            ),
        )
        // Both rows carry the words: the field itself (its own hint) and the container around it (borrowed). The
        // container is the tap target, and the point of the rule is that it has a name at all.
        val rows = collect(root).elements
        val container = rows.singleOrNull { it.actionable && it.label == "搜索商品/品牌" && it.role == ElementRole.OTHER }
        assertNotNull(
            "the container speaks for its child's hint: " + rows.joinToString { "${it.role}:${it.label}" },
            container,
        )
    }

    @Test
    fun anEditTextWithThePlatformsSearchClassIsASearchField() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "androidx.appcompat.widget.SearchView\$SearchAutoComplete",
                    role = ElementRole.EDIT_TEXT,
                    editable = true,
                    hint = "搜索",
                    bounds = Bounds(0, 0, 500, 100),
                ),
            ),
        )
        val element = collect(root).elements.single()
        assertTrue("Mika reads the search control by class name", element.searchField)
        assertEquals("搜索", element.label)
    }

    @Test
    fun anOrdinaryTextFieldIsNotASearchField() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "android.widget.EditText",
                    role = ElementRole.EDIT_TEXT,
                    editable = true,
                    hint = "手机号",
                    bounds = Bounds(0, 0, 500, 100),
                ),
            ),
        )
        assertFalse(collect(root).elements.single().searchField)
    }

    @Test
    fun aCredentialChildsWordsNeverBecomeTheParentsLabel() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = Bounds(0, 0, 500, 100),
                    clickable = true,
                    inner = listOf(
                        Node(
                            path = "0.0.0",
                            className = "android.widget.EditText",
                            role = ElementRole.EDIT_TEXT,
                            editable = true,
                            text = "123456",
                            credential = true,
                            bounds = Bounds(0, 0, 500, 100),
                        ),
                    ),
                ),
            ),
        )
        val result = collect(root)
        assertTrue(
            "an OTP's digits are not a label: ${result.elements.map { it.label }}",
            result.elements.none { it.label?.contains("123456") == true },
        )
    }

    @Test
    fun theVisitBudgetSaysWhenItCutTheTree() {
        // A flat list of 700 named rows under one root: more than MAX_VISITS, so the answer must say it is partial.
        val rows = (0 until 700).map { index ->
            Node(
                path = "0.$index",
                className = "android.widget.TextView",
                role = ElementRole.TEXT,
                text = "row $index",
                bounds = Bounds(0, index, 100, index + 10),
            )
        }
        val result = collect(Node(path = "0", inner = rows))
        assertTrue("a cut tree is reported as cut", result.truncated)
        assertEquals(ElementCollect.MAX_VISITS, result.visited)
    }

    @Test
    fun aRecordIsOnlyKeptWhenAskedFor() {
        val quiet = collect(jdSearchBar())
        assertTrue("no record for a release build", quiet.nodes.isEmpty())
        val recorded = ElementCollect.collect(jdSearchBar(), windowId = 42, ownPackage = "dev.pocketagent.appui", record = true)
        assertTrue("a debug read keeps every visited node", recorded.nodes.size > quiet.elements.size)
        assertTrue(
            "and every one says what became of it",
            recorded.nodes.all { it.outcome is Outcome.Kept || it.outcome is Outcome.Dropped },
        )
        assertTrue(
            "the input area's verdict names why it is kept",
            recorded.nodes.any {
                it.path == "0.3.0.0.0.0.1.1" &&
                    (it.outcome as? Outcome.Kept)?.because == KeptBecause.ANONYMOUS_INTERACTIVE
            },
        )
        assertNull(
            "an unnamed wrapper is not 'anonymous interactive'",
            recorded.nodes.firstOrNull {
                it.path == "0.3" && (it.outcome as? Outcome.Kept)?.because == KeptBecause.ANONYMOUS_INTERACTIVE
            },
        )
    }

    @Test
    fun ourOwnWindowsContentIsPrunedWithItsSubtree() {
        val root = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.0",
                    pkg = "dev.pocketagent.appui",
                    className = "android.widget.TextView",
                    role = ElementRole.TEXT,
                    text = "chat",
                ),
                Node(path = "0.1", className = "android.widget.TextView", role = ElementRole.TEXT, text = "page"),
            ),
        )
        val result = collect(root, record = true)
        assertEquals("own UI is never on the screen's table", listOf("page"), result.elements.map { it.label })
        assertEquals(DropReason.OWN_PACKAGE, (result.nodes.first().outcome as? Outcome.Dropped)?.reason)
    }

    @Test
    fun theSearchBarAloneIsStillNotEnoughAndThatIsThePortalSecondEvidence() {
        // Portal:121 keeps the subtree of a node that survived the filter. Here the *label* alone is not the bar: the
        // point of this whole file is that the label plus the controls is the bar. This test states the shape the old
        // collector left the model with, so a regression to it fails on something that says why it is wrong.
        val onlyTheLabel = Node(
            path = "0",
            inner = listOf(
                Node(
                    path = "0.3",
                    viewId = "com.jingdong.app.mall:id/bjg",
                    className = "android.widget.RelativeLayout",
                    contentDescription = "搜索栏",
                    bounds = Bounds(0, 297, 1260, 418),
                ),
            ),
        )
        val result = collect(onlyTheLabel)
        assertEquals("one row, no target", 0, result.elements.count { it.actionable })
        assertEquals(listOf("搜索栏"), result.elements.map { it.label })
    }
}
