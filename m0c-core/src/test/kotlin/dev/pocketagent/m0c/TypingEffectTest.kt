package dev.pocketagent.m0c

import dev.pocketagent.engine.ScreenSearch
import dev.pocketagent.engine.TextLanded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W1b: typing lands, and a send really left the composer.
 *
 * The three retry rules exist because a type that reported an error may still have landed. Guessing either way
 * has a bad failure: retyping doubles the message, giving up loses text the owner already dictated.
 */
class TypingEffectTest {

    @Test
    fun aFieldHoldingTheTextCountsAsTyped() {
        // The runner answered late or with an error after typing. The text is there; typing again would double it.
        assertEquals(
            TextLanded.AfterFailure.AlreadyThere,
            TextLanded.afterFailure("今晚七点到家", "今晚七点到家"),
        )
    }

    @Test
    fun anEmptyFieldIsRetriedOnce() {
        // Nothing to double, and a second try is what the "type it again" expectation is based on.
        assertEquals(TextLanded.AfterFailure.RetryOnce, TextLanded.afterFailure("今晚七点到家", ""))
        assertEquals(TextLanded.AfterFailure.RetryOnce, TextLanded.afterFailure("hi", "   "))
    }

    @Test
    fun anythingElseIsNeverRetyped() {
        // Someone else's text, a half-typed field, an unreadable one: retyping here is how a message ends up twice.
        assertEquals(TextLanded.AfterFailure.DoNotRetype, TextLanded.afterFailure("今晚七点到家", "今晚"))
        assertEquals(TextLanded.AfterFailure.DoNotRetype, TextLanded.afterFailure("今晚七点到家", "别人写的话"))
        assertEquals(TextLanded.AfterFailure.DoNotRetype, TextLanded.afterFailure("今晚七点到家", null))
    }

    @Test
    fun aSendIsConfirmedByTheComposerBeingEmpty() {
        assertEquals(TextLanded.SendCheck.LeftTheField, TextLanded.afterSend("今晚七点到家", ""))
    }

    @Test
    fun aComposerStillHoldingTheTextMeansNothingWasSent() {
        assertEquals(TextLanded.SendCheck.StillInTheField, TextLanded.afterSend("今晚七点到家", "今晚七点到家"))
    }

    @Test
    fun aComposerHoldingSomethingElseCountsAsSent() {
        // The field was cleared and a new draft started: the message left.
        assertEquals(TextLanded.SendCheck.LeftTheField, TextLanded.afterSend("今晚七点到家", "下一句"))
    }

    @Test
    fun anUnreadableComposerIsNotEvidenceOfASend() {
        // Claiming "sent" from a failed read is the wrong way to be wrong: it hides a message that never left.
        assertEquals(TextLanded.SendCheck.StillInTheField, TextLanded.afterSend("x", null))
    }

    @Test
    fun scrollToFindsWhatIsOnScreenWithoutSwiping() {
        assertEquals(ScreenSearch.Step.Found(), ScreenSearch.scrollTo(true, "sig", "sig", swipesUsed = 0))
    }

    @Test
    fun scrollToSwipesOnlyAfterARead() {
        // Read, then decide: the signature is the screen just read, so a swipe is never issued from a stale view.
        val step = ScreenSearch.scrollTo(false, "sig2", "sig1", swipesUsed = 0)
        assertEquals(ScreenSearch.Step.Swipe(ScreenSearch.Direction.DOWN), step)
    }

    @Test
    fun scrollToStopsWhenTheListEnds() {
        // The same screen twice means the list cannot move further; twenty more swipes would say the same thing.
        val step = ScreenSearch.scrollTo(false, "same", "same", swipesUsed = 3)
        assertEquals(ScreenSearch.Step.GaveUp(ScreenSearch.Reason.SCREEN_DID_NOT_MOVE), step)
    }

    @Test
    fun scrollToStopsAtItsBudget() {
        val step = ScreenSearch.scrollTo(false, "b", "a", swipesUsed = ScreenSearch.MAX_SWIPES)
        assertEquals(ScreenSearch.Step.GaveUp(ScreenSearch.Reason.OUT_OF_SWIPES), step)
    }

    @Test
    fun anUnreadableScrollIsNotBlindlySwiped() {
        assertEquals(
            ScreenSearch.Step.GaveUp(ScreenSearch.Reason.UNREADABLE),
            ScreenSearch.scrollTo(false, null, "a", swipesUsed = 0),
        )
    }

    @Test
    fun waitUntilSucceedsWhenTheThingIsGone() {
        // "wait until the spinner is gone" on a screen with no spinner is satisfied immediately; that is what the
        // owner asked for, not a wait for a spinner that will never appear.
        assertEquals(ScreenSearch.Step.Found(), ScreenSearch.waitUntil(satisfied = true, elapsedMs = 0, timeoutMs = 5_000))
    }

    @Test
    fun waitUntilReadsAgainUntilItTimesOut() {
        val waiting = ScreenSearch.waitUntil(satisfied = false, elapsedMs = 100, timeoutMs = 5_000)
        assertTrue(waiting is ScreenSearch.Step.Swipe, "it must keep reading, not give up early: $waiting")
        assertEquals(
            ScreenSearch.Step.GaveUp(ScreenSearch.Reason.TIMED_OUT),
            ScreenSearch.waitUntil(satisfied = false, elapsedMs = 5_000, timeoutMs = 5_000),
        )
    }

    @Test
    fun settledNeedsTwoIdenticalReads() {
        // One repeat is enough: a screen that moved between two consecutive reads is not settled.
        assertTrue(ScreenSearch.settled("a", "a"))
        assertTrue(!ScreenSearch.settled("a", "b"))
        assertTrue(!ScreenSearch.settled(null, "a"), "a first read cannot be settled")
    }
}
