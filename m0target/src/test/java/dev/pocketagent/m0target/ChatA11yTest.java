package dev.pocketagent.m0target;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * M08c: m0target's Inbox publishes exactly the three accessibility metadata keys the observation projection reads.
 *
 * One key per node; the title's original view id and displayed name are unchanged; values are the stable ids a
 * conversation route and an outgoing/incoming message carry. Robolectric, no device.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "zh-w411dp-h891dp-xxhdpi")
public class ChatA11yTest {

    private static final java.util.Set<String> OUR_KEYS = java.util.Set.of(
            ChatA11y.KEY_ROUTE, ChatA11y.KEY_OUTGOING, ChatA11y.KEY_INCOMING);

    private static java.util.Set<String> keysOf(AccessibilityNodeInfo node) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String key : OUR_KEYS) {
            if (node.getExtras().containsKey(key)) keys.add(key);
        }
        return keys;
    }

    @Test
    public void theTitlePublishesOneStableRouteAndKeepsItsNameAndViewId() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        TextView title = activity.findViewById(R.id.title);
        String name = title.getText().toString();

        MainActivity.setConversationRouteForTest("chat.alpha");
        AccessibilityNodeInfo info = title.createAccessibilityNodeInfo();
        assertEquals("chat.alpha", info.getExtras().getString(ChatA11y.KEY_ROUTE));
        assertEquals("the name is still the displayed text", name, title.getText().toString());
        assertEquals("the original title view id is untouched", R.id.title, title.getId());
        assertEquals("one metadata key on this node", java.util.Set.of(ChatA11y.KEY_ROUTE), keysOf(info));

        MainActivity.setConversationRouteForTest("chat.beta");
        assertEquals("chat.beta", title.createAccessibilityNodeInfo().getExtras().getString(ChatA11y.KEY_ROUTE));
        assertEquals("the same display name, another conversation", name, title.getText().toString());
    }

    @Test
    public void bubblesPublishExactlyOneDirectionKeyEach() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        MainActivity.setConversationRouteForTest("chat.alpha");

        MainActivity.addBubbleForTest("你好", "m.out.1", "out");
        MainActivity.addBubbleForTest("你好", "m.in.1", "in");
        LinearLayout messages = activity.findViewById(R.id.messages);
        assertEquals(2, messages.getChildCount());

        AccessibilityNodeInfo outgoing = ((TextView) messages.getChildAt(0)).createAccessibilityNodeInfo();
        AccessibilityNodeInfo incoming = ((TextView) messages.getChildAt(1)).createAccessibilityNodeInfo();
        assertEquals("m.out.1", outgoing.getExtras().getString(ChatA11y.KEY_OUTGOING));
        assertNull(outgoing.getExtras().getString(ChatA11y.KEY_INCOMING));
        assertEquals(1, keysOf(outgoing).size());
        assertEquals("m.in.1", incoming.getExtras().getString(ChatA11y.KEY_INCOMING));
        assertNull(incoming.getExtras().getString(ChatA11y.KEY_OUTGOING));
        assertEquals(1, keysOf(incoming).size());

        // A real send gets its own stable id (m1), and the dump path reads the same keys.
        ((EditText) activity.findViewById(R.id.input)).setText("由真实发送产生");
        activity.sendMessage();
        AccessibilityNodeInfo sent = ((TextView) messages.getChildAt(messages.getChildCount() - 1))
                .createAccessibilityNodeInfo();
        assertEquals("m1", sent.getExtras().getString(ChatA11y.KEY_OUTGOING));
        assertNull(sent.getExtras().getString(ChatA11y.KEY_INCOMING));

        String snapshot = MainActivity.a11ySnapshotForTest();
        assertTrue(snapshot.contains("\"route\":\"chat.alpha\""));
        assertTrue(snapshot.contains("\"id\":\"m.out.1\""));
        assertTrue(snapshot.contains("\"direction\":\"in\""));
    }

    @Test
    public void anInvalidValuePublishesNoKeyInsteadOfAnAmbiguousOne() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        TextView title = activity.findViewById(R.id.title);

        MainActivity.setConversationRouteForTest("chat.with space");
        assertNull(title.createAccessibilityNodeInfo().getExtras().getString(ChatA11y.KEY_ROUTE));
        MainActivity.addBubbleForTest("你好", "m/out/1", "out");
        LinearLayout messages = activity.findViewById(R.id.messages);
        assertNull(((TextView) messages.getChildAt(0)).createAccessibilityNodeInfo()
                .getExtras().getString(ChatA11y.KEY_OUTGOING));

        assertTrue(ChatA11y.isValid("chat:alpha-1"));
        assertFalse(ChatA11y.isValid(""));
        assertFalse(ChatA11y.isValid("a b"));
        assertFalse(ChatA11y.isValid("a".repeat(97)));
        assertTrue(ChatA11y.isValid("a".repeat(96)));
    }

    @Test
    public void aScreenCreatedAfterTheRouteWasSetPublishesIt() {
        // M08d: a staged run opens the inbox on its task display *after* the harness set the route; the new screen
        // must carry it, or every device leg of the send stage is refused as unreadable before the card.
        MainActivity.setConversationRouteForTest("chat.alpha");
        try {
            MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
            TextView title = activity.findViewById(R.id.title);
            assertEquals("chat.alpha", title.createAccessibilityNodeInfo().getExtras().getString(ChatA11y.KEY_ROUTE));
        } finally {
            MainActivity.setConversationRouteForTest(null);
        }
        MainActivity fresh = Robolectric.buildActivity(MainActivity.class).setup().get();
        TextView freshTitle = fresh.findViewById(R.id.title);
        assertNull("a cleared route is not published", freshTitle.createAccessibilityNodeInfo().getExtras().getString(ChatA11y.KEY_ROUTE));
    }
}
