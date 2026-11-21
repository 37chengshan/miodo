package dev.pocketagent.m0c

import dev.pocketagent.routines.ReplayNode
import dev.pocketagent.routines.RoutineResolver
import dev.pocketagent.routines.RoutineTarget
import dev.pocketagent.routines.TargetResolution
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4b: finding the recorded element on a live screen — and refusing when it is not there.
 *
 * Every test here is about the difference between "the screen looks similar" and "this is the element". A replay that
 * gets that wrong taps something the owner never tapped.
 */
class RoutineResolverTest {

    private fun node(
        label: String?,
        role: String = "button",
        id: String? = null,
        x: Double = 0.5,
        y: Double = 0.5,
        fromPicture: Boolean = false,
        ref: String = "r-$label-$x-$y",
    ) = ReplayNode(id, role, label, ref, x, y, fromPicture)

    private fun target(label: String?, role: String = "", id: String? = null, x: Double = -1.0, y: Double = -1.0) =
        RoutineTarget(role = role, label = label, identifier = id, xFraction = x, yFraction = y)

    @Test
    fun `the one element that reads the recorded label is the match`() {
        val found = RoutineResolver.resolve(target("发送"), listOf(node("发送"), node("取消")))
        assertTrue(found is TargetResolution.Found)
        assertEquals("发送", (found as TargetResolution.Found).node.label)
    }

    @Test
    fun `a different page with other words is a miss, not a guess`() {
        val found = RoutineResolver.resolve(target("发送"), listOf(node("搜索"), node("聊天")))
        assertEquals(TargetResolution.Missing, found)
    }

    @Test
    fun `a screen with two matches and no recorded place is ambiguous, so the replay stops`() {
        val found = RoutineResolver.resolve(target("发送"), listOf(node("发送", x = 0.2), node("发送", x = 0.8)))
        assertTrue(found is TargetResolution.Ambiguous, "two identical buttons and no evidence is a stop")
    }

    @Test
    fun `the recorded place picks between two matches that a person could tell apart`() {
        val found = RoutineResolver.resolve(
            target("发送", x = 0.85, y = 0.91),
            listOf(node("发送", x = 0.15, y = 0.1), node("发送", x = 0.85, y = 0.92)),
        )
        assertTrue(found is TargetResolution.Found)
        assertEquals(0.85, (found as TargetResolution.Found).node.xFraction)
    }

    /**
     * The case a route must not handle by picking the nearer one: two rows of a list are a coin toss apart, and a
     * replay that picks wrong sends a message to the wrong person.
     */
    @Test
    fun `two matches the same distance from the recorded place are ambiguous even with a place`() {
        val found = RoutineResolver.resolve(
            target("发送", x = 0.5, y = 0.5),
            listOf(node("发送", x = 0.5, y = 0.45), node("发送", x = 0.5, y = 0.55)),
        )
        assertTrue(found is TargetResolution.Ambiguous)
    }

    @Test
    fun `the resource id is the strongest evidence even when the label was translated`() {
        val found = RoutineResolver.resolve(
            target("Send", id = "com.app:id/send"),
            listOf(node("发送", id = "com.app:id/send")),
        )
        assertTrue(found is TargetResolution.Found, "the app itself said which element this is")
    }

    @Test
    fun `a container is never the target, however well its label matches`() {
        val found = RoutineResolver.resolve(
            target("聊天"),
            listOf(node("聊天", role = "recyclerview"), node("聊天", role = "button")),
        )
        assertTrue(found is TargetResolution.Found)
        assertEquals("button", (found as TargetResolution.Found).node.role)
    }

    @Test
    fun `a node read from a screenshot is never a replay target`() {
        val found = RoutineResolver.resolve(target("发送"), listOf(node("发送", fromPicture = true)))
        assertEquals(TargetResolution.Missing, found)
    }

    /**
     * The loop truncates a long label to 22 characters plus an ellipsis, so a recorded label is a prefix of the live
     * one. Exact comparison would fail on the element it was recorded from.
     */
    @Test
    fun `a recorded prefix still matches the full live label`() {
        assertTrue(RoutineResolver.labelMatches("确认并发送这条", "确认并发送这条消息"))
        assertTrue(RoutineResolver.labelMatches("Send", "send"))
    }

    @Test
    fun `a live label shorter than the recorded one is a different element`() {
        assertFalse(
            RoutineResolver.labelMatches("确认并发送这条消息", "确认并发送"),
            "a heading where the button was is not the button",
        )
    }

    @Test
    fun `a recorded role narrows the match`() {
        val nodes = listOf(node("发送", role = "text"), node("发送", role = "button"))
        val found = RoutineResolver.resolve(target("发送", role = "button"), nodes)
        assertTrue(found is TargetResolution.Found)
        assertEquals("button", (found as TargetResolution.Found).node.role)
    }

    @Test
    fun `a target with neither id nor label matches nothing`() {
        assertEquals(TargetResolution.Missing, RoutineResolver.resolve(target(null), listOf(node("发送"))))
    }

    @Test
    fun `the expectation check is a containment, because a recorded fragment is not the whole row`() {
        val nodes = listOf(node("Networks, 3 available"), node("Done"))
        assertTrue(RoutineResolver.carries(nodes, listOf("Networks")))
        assertTrue(RoutineResolver.carries(nodes, emptyList()))
        assertFalse(RoutineResolver.carries(nodes, listOf("Bluetooth")), "one missing text fails the step")
    }
}
