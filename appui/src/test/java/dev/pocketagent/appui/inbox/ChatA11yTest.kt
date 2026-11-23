package dev.pocketagent.appui.inbox

import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import dev.pocketagent.appui.R
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M08c: the own Inbox publishes exactly the three accessibility metadata keys the observation projection reads.
 *
 * One key per node, a stable value, the original title view id untouched (the name stays the displayed name) — the
 * data contract, tested without a device or the accessibility backend.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class ChatA11yTest {

    private val ourKeys = setOf(ChatA11y.KEY_ROUTE, ChatA11y.KEY_OUTGOING, ChatA11y.KEY_INCOMING)

    private fun keysOf(node: AccessibilityNodeInfo): Set<String> =
        ourKeys.filter { node.extras.containsKey(it) }.toSet()

    /** The route is a static of the `:inbox` process; a test must not inherit the last one's. */
    @Before
    fun freshProcessState() = InboxActivity.resetForTest()

    @Test
    fun aScreenNoHookTouchedPublishesTheDefaultRoute() {
        // 11-22: the release contract. A phone has no test hooks, and without a route every send is refused.
        val activity = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        val title = activity.findViewById<TextView>(R.id.title)
        assertEquals(InboxActivity.DEFAULT_ROUTE, title.createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))
        assertTrue(ChatA11y.isValid(InboxActivity.DEFAULT_ROUTE))
    }

    @Test
    fun aScreenBroughtBackAfterANewerOneIsTheOneTheHooksReach() {
        // 11-22 (OCR): B's onDestroy left current null, so a clear after returning to A never reached A.
        val a = Robolectric.buildActivity(InboxActivity::class.java).setup()
        val b = Robolectric.buildActivity(InboxActivity::class.java).setup()
        a.pause()
        b.pause().stop().destroy()
        a.resume()
        InboxActivity.setConversationRouteForTest(null)
        assertNull(a.get().findViewById<TextView>(R.id.title).createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))
    }

    @Test
    fun aRecreatedScreenKeepsTheCurrentRouteAndResetRestoresTheDefault() {
        InboxActivity.setConversationRouteForTest("chat.beta")
        val again = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        val title = again.findViewById<TextView>(R.id.title)
        assertEquals("chat.beta", title.createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))

        InboxActivity.setConversationRouteForTest(null)
        val cleared = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        assertNull("a cleared route stays cleared", cleared.findViewById<TextView>(R.id.title)
            .createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))

        InboxActivity.resetForTest()
        assertEquals(InboxActivity.DEFAULT_ROUTE, cleared.findViewById<TextView>(R.id.title)
            .createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))
    }

    @Test
    fun theTitlePublishesOneStableRouteAndKeepsItsNameAndViewId() {
        val activity = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        val title = activity.findViewById<TextView>(R.id.title)
        val before = title.text.toString()

        InboxActivity.setConversationRouteForTest("chat.alpha")

        val info = title.createAccessibilityNodeInfo()
        assertEquals("chat.alpha", info.extras.getString(ChatA11y.KEY_ROUTE))
        assertEquals("the title still shows the recipient's name", before, title.text.toString())
        assertEquals("the original title view id is untouched", R.id.title, title.id)
        assertEquals("one metadata key on this node", setOf(ChatA11y.KEY_ROUTE), keysOf(info))

        // The same visible name with another route is a different conversation; the name does not move.
        InboxActivity.setConversationRouteForTest("chat.beta")
        val second = title.createAccessibilityNodeInfo()
        assertEquals("chat.beta", second.extras.getString(ChatA11y.KEY_ROUTE))
        assertEquals(before, title.text.toString())
    }

    @Test
    fun bubblesPublishExactlyOneDirectionKeyEach() {
        val activity = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        val title = activity.findViewById<TextView>(R.id.title)
        InboxActivity.setConversationRouteForTest("chat.alpha")

        InboxActivity.addBubbleForTest("你好", "m.out.1", "out")
        InboxActivity.addBubbleForTest("你好", "m.in.1", "in")

        val bubbles = activity.findViewById<android.widget.LinearLayout>(R.id.messages)
        assertEquals(2, bubbles.childCount)
        val outgoing = (bubbles.getChildAt(0) as TextView).createAccessibilityNodeInfo()
        val incoming = (bubbles.getChildAt(1) as TextView).createAccessibilityNodeInfo()
        assertEquals("the owner's bubble", "m.out.1", outgoing.extras.getString(ChatA11y.KEY_OUTGOING))
        assertNull("and not also an inbound key", outgoing.extras.getString(ChatA11y.KEY_INCOMING))
        assertEquals(1, keysOf(outgoing).size)
        assertEquals("the other side's bubble", "m.in.1", incoming.extras.getString(ChatA11y.KEY_INCOMING))
        assertNull(incoming.extras.getString(ChatA11y.KEY_OUTGOING))
        assertEquals(1, keysOf(incoming).size)

        // The dump path reads the same two ids and directions; the title route is beside the unchanged name.
        val snapshot = JSONObject(InboxActivity.a11ySnapshotForTest())
        assertEquals("chat.alpha", snapshot.getString("route"))
        assertEquals("测试收件人", snapshot.getString("title"))
        val rows = snapshot.getJSONArray("bubbles")
        assertEquals("out", rows.getJSONObject(0).getString("direction"))
        assertEquals("m.out.1", rows.getJSONObject(0).getString("id"))
        assertEquals("in", rows.getJSONObject(1).getString("direction"))
        assertEquals("m.in.1", rows.getJSONObject(1).getString("id"))
        assertEquals("你好", rows.getJSONObject(0).getString("text"))

        // A send made through the real UI gets its own stable id (m1), not the test one.
        activity.findViewById<android.widget.EditText>(R.id.input).setText("由真实发送产生")
        activity.sendMessage()
        val sent = (bubbles.getChildAt(bubbles.childCount - 1) as TextView).createAccessibilityNodeInfo()
        assertEquals("m1", sent.extras.getString(ChatA11y.KEY_OUTGOING))
        assertNull(sent.extras.getString(ChatA11y.KEY_INCOMING))
    }

    @Test
    fun anInvalidValuePublishesNoKeyInsteadOfAnAmbiguousOne() {
        val activity = Robolectric.buildActivity(InboxActivity::class.java).setup().get()
        val title = activity.findViewById<TextView>(R.id.title)

        InboxActivity.setConversationRouteForTest("chat.with space")
        assertNull(title.createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_ROUTE))
        InboxActivity.addBubbleForTest("你好", "m/out/1", "out")
        val bubbles = activity.findViewById<android.widget.LinearLayout>(R.id.messages)
        val bubble = bubbles.getChildAt(0) as TextView
        assertNull(bubble.createAccessibilityNodeInfo().extras.getString(ChatA11y.KEY_OUTGOING))

        assertTrue("colons and hyphens are allowed", ChatA11y.isValid("chat:alpha-1"))
        assertFalse("empty is not a stable id", ChatA11y.isValid(""))
        assertFalse("a space is not", ChatA11y.isValid("a b"))
        assertFalse("97 characters is over the limit", ChatA11y.isValid("a".repeat(97)))
        assertTrue("96 characters is the limit", ChatA11y.isValid("a".repeat(96)))
    }
}
