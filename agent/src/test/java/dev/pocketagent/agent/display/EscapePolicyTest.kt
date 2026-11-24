package dev.pocketagent.agent.display

import dev.pocketagent.agent.RunMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VD-1124 §6: when the app escaped and the pull-back budget is spent, the mode decides — once.
 *
 * The review's constraint: do not build a second question mechanism. Auto asks through the existing degrade card
 * (`DegradeNotice` + `answerDegrade`); VirtualOnly stops with the cause; Foreground is already on the owner's screen
 * and must not stop, because stopping would be the app refusing the task it was told to do.
 */
class EscapePolicyTest {

    @Test
    fun autoAsksBeforeTakingTheOwnersScreen() {
        assertEquals(
            EscapePolicy.Action.Ask,
            EscapePolicy.actionFor(RunMode.Auto, onOwnerScreen = false),
        )
    }

    @Test
    fun virtualOnlyNeverTakesIt() {
        assertEquals(
            EscapePolicy.Action.Stop,
            EscapePolicy.actionFor(RunMode.VirtualOnly, onOwnerScreen = false),
        )
    }

    @Test
    fun foregroundKeepsRunningBecauseItIsAlreadyThere() {
        // The run was started on the owner's screen by request; "the app escaped" cannot happen to it.
        assertEquals(
            EscapePolicy.Action.Stay,
            EscapePolicy.actionFor(RunMode.Foreground, onOwnerScreen = true),
        )
        assertEquals(
            "and even a Foreground run recorded as not-on-main does not stop: its screen *is* the main one",
            EscapePolicy.Action.Stay,
            EscapePolicy.actionFor(RunMode.Foreground, onOwnerScreen = false),
        )
    }

    @Test
    fun anAutoRunThatAlreadyAskedDoesNotAskAgain() {
        // Auto that fell back earlier is on the owner's screen with their yes; asking a second time for the same
        // screen would be the app doubting an answer it already has.
        assertEquals(
            EscapePolicy.Action.Stay,
            EscapePolicy.actionFor(RunMode.Auto, onOwnerScreen = true),
        )
    }

    @Test
    fun noModeEverReturnsNothing() {
        // Exhaustiveness as a behaviour: every mode on both sides of onOwnerScreen has one answer.
        for (mode in RunMode.entries) {
            for (onOwner in listOf(true, false)) {
                val action = EscapePolicy.actionFor(mode, onOwner)
                assertEquals(
                    "each (mode, onOwner) pair has exactly one action",
                    1,
                    listOf(action).distinct().size,
                )
            }
        }
    }

    @Test
    fun theCapHandsTheSameGaveUpToEveryModeAndTheModeDecides() {
        // One number, one destination. After EscapedApp's budget is spent the caller passes its GaveUp to this rule;
        // nothing else has a budget of its own, so the three modes cannot be reached by two different counters.
        val spent = EscapedApp(pkg = "com.taobao.taobao", ownDisplay = 5)
        val listing = "RootTask id=41 bounds=[0,0][1080,2400] displayId=0 userId=0\n" +
            "  taskId=41: com.taobao.taobao/com.taobao.taobao.Main bounds=[0,0][1080,2400]"
        repeat(EscapedApp.MAX_ATTEMPTS) { spent.judge(listing) }
        assertEquals("the second mechanism's extra budget is gone", EscapedApp.Verdict.GaveUp, spent.judge(listing))

        assertEquals("Auto asks through the existing card", EscapePolicy.Action.Ask, EscapePolicy.actionFor(RunMode.Auto, false))
        assertEquals("VirtualOnly stops with the cause", EscapePolicy.Action.Stop, EscapePolicy.actionFor(RunMode.VirtualOnly, false))
        assertEquals("Foreground keeps running on the screen it owns", EscapePolicy.Action.Stay, EscapePolicy.actionFor(RunMode.Foreground, true))
    }
}
