package dev.pocketagent.engine

/**
 * The shapes a target's `ref` can take, and which of them the platform's own finder accepts.
 *
 * CAP-2 (Android 17): Google Messages is Compose-based and advertises its ids as **bare names** — the recipient
 * field's `viewIdResourceName` is `ContactSearchField`, not `com.google.android.apps.messaging:id/ContactSearchField`.
 * The collector keeps exactly what the platform says, so the element's ref is that bare name; but
 * `AccessibilityNodeInfo.findAccessibilityNodeInfosByViewId` only resolves *qualified* ids, so every write to the
 * field came back `node_missing` (msg01 20261129-134052, 3/3 runs). The device layer resolves the bare form by
 * matching the node's own advertised id; this object is the one decision both sides share, and it is pure.
 */
object TargetRefs {

    /** The collector's positional fallback, `path:<windowId>:<indexes>`. */
    fun isPath(ref: String): Boolean = ref.startsWith("path:")

    /**
     * Whether the platform's `findAccessibilityNodeInfosByViewId` can be asked for [ref].
     *
     * A qualified id is `android:id/title` or `com.android.settings:id/wifi_switch`; the platform's finder needs the
     * `:id/` form. A bare name (a Compose id) and a positional path are not that, and asking anyway throws/is empty.
     */
    fun usableAsViewId(ref: String): Boolean = !isPath(ref) && ref.contains(":id/")
}
