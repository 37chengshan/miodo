package dev.pocketagent.appui.ui

import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.agent.WaitingForOwner.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerChoicesTest {
    private fun wait(vararg a: Action, problem: WaitingForOwner.Problem? = null) =
        WaitingForOwner(1, WaitingForOwner.Kind.Blocked, null, a.toList(), 0L, problem)
    private val all = arrayOf(Action.TakeOver, Action.Handled, Action.FinishedMyself, Action.Skip, Action.Cancel)

    // U25 (tt 12-02): "我弄好了" leads, "I finished it myself" has no button of its own, at most three show.
    @Test fun doneLeadsThenTakeOverAndSkipWithCancelBehindMore() {
        assertEquals(listOf(Action.Handled, Action.TakeOver) to listOf(Action.Skip, Action.Cancel), ownerChoices(wait(*all), false))
    }

    @Test fun onceItIsInTheirHandsTakeOverIsGone() {
        val (shown, more) = ownerChoices(wait(*all), true)
        assertEquals(listOf(Action.Handled), shown)
        assertTrue(Action.TakeOver !in shown + more)
    }

    @Test fun aLoneCancelShowsInTheOpen() {
        assertEquals(listOf(Action.Handled, Action.TakeOver, Action.Cancel) to emptyList<Action>(),
            ownerChoices(wait(Action.TakeOver, Action.Handled, Action.Cancel), false))
        assertEquals(listOf(Action.Cancel) to emptyList<Action>(), ownerChoices(wait(Action.Answer, Action.Cancel), false))
    }

    @Test fun neverMoreThanThreeInTheOpenAndNoFinishedMyself() {
        val (shown, more) = ownerChoices(wait(*all), false)
        assertTrue(shown.size + (if (more.isEmpty()) 0 else 1) <= 3)
        assertTrue(Action.FinishedMyself !in shown + more)
        assertTrue(Action.TakeOver !in ownerChoices(wait(*all, problem = WaitingForOwner.Problem.NoTaskDisplay), false).let { it.first + it.second })
    }
}
