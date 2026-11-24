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

    @Test fun twoChoicesInTheOpenAndCancelLast() {
        assertEquals(listOf(Action.TakeOver, Action.Skip) to listOf(Action.Handled, Action.FinishedMyself, Action.Cancel), ownerChoices(wait(*all), false))
    }

    @Test fun onceItIsInTheirHandsHandledComesFirstAndTakeOverIsGone() {
        val (shown, more) = ownerChoices(wait(*all), true)
        assertEquals(listOf(Action.Handled, Action.FinishedMyself), shown)
        assertTrue(Action.TakeOver !in more)
    }

    @Test fun nothingTheRunDidNotOfferAndNothingLost() {
        assertEquals(emptyList<Action>() to listOf(Action.Cancel), ownerChoices(wait(Action.Answer, Action.Cancel), false))
        val (shown, more) = ownerChoices(wait(*all), false)
        assertEquals(all.toSet(), (shown + more).toSet())
        assertTrue(Action.TakeOver !in ownerChoices(wait(*all, problem = WaitingForOwner.Problem.NoTaskDisplay), false).let { it.first + it.second })
    }
}
