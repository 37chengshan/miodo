package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07a: a slot is a value that was *seen*, with where and when; a model may only point at one.
 *
 * The failure this prevents is the one the whole feature exists for: "18°C 多云" read on a weather page, summarised
 * by a model, then written as "25°C 晴" into a message the owner sends to their mother. Here the model's claim is
 * only a search key; if it does not match a screen line, there is no value, and the next step is told so.
 */
class EvidenceSlotTest {

    private val now = 1_700_000_000_000L
    private val weatherPkg = "com.eg.weather"
    private val chatPkg = "com.tencent.mm"

    private val weather = Subtask(title = "查天气", app = "天气", pkg = weatherPkg, produces = SlotName("weather"))
    private val chat = Subtask(title = "发给妈妈", app = "微信", pkg = chatPkg, needs = listOf(SlotNeed(SlotName("weather"), SlotShape.NUMBER)))
    private val place = Subtask(title = "查地址", app = "地图", pkg = "com.eg.maps", produces = SlotName("place"))

    private fun state(vararg steps: Subtask) = CrossAppRunState(
        runId = "run-1", subtasks = steps.toList(),
        allowed = AllowedApps(setOf(weatherPkg, chatPkg, "com.eg.maps")), displayId = 4, now = { now },
    )

    private fun fact(pkg: String, text: String, stamp: String = "g1", run: String = "run-1", at: Long = now) =
        ObservedFact(runId = run, sourcePkg = pkg, text = text, stamp = stamp, observedAt = at)

    @Test
    fun slotOnlyFromObservedFact() {
        val name = SlotName("weather")
        // The model says it is warmer than the screen does: no observed line matches, so there is no slot.
        assertNull(
            "a claim does not match any observation, so it is not a value",
            EvidenceSlots.produce(name, SlotShape.TEXT, "25°C 晴", listOf(fact(weatherPkg, "18°C 多云")), "run-1", now),
        )
        assertNull(
            "and no claim is no value",
            EvidenceSlots.produce(name, SlotShape.TEXT, null, listOf(fact(weatherPkg, "18°C 多云")), "run-1", now),
        )
        // The claim points at the observed line: the slot carries the screen's text, package, stamp and time.
        val slot = EvidenceSlots.produce(name, SlotShape.TEXT, "18°C 多云", listOf(fact(weatherPkg, "18°C 多云", stamp = "g7")), "run-1", now)!!
        assertEquals("18°C 多云", slot.text)
        assertEquals(weatherPkg, slot.sourcePkg)
        assertEquals("g7", slot.stamp)
        assertEquals(now, slot.expiry - EvidenceSlots.DEFAULT_TTL_MS)

        // The comparison form follows the consumer's shape, the stored text stays verbatim: a NUMBER consumer
        // compares 18 with 18, a person still reads "18°C 多云" on the card.
        val numeric = EvidenceSlots.produce(name, SlotShape.NUMBER, "18", listOf(fact(weatherPkg, "18°C 多云")), "run-1", now)!!
        assertEquals("the text is the screen's", "18°C 多云", numeric.text)
        assertEquals("18", numeric.normalizedValue)
    }

    @Test
    fun slotOnlyFromObservedFactAtTheRunLevelToo() = runBlocking {
        // The same rule through the state machine: a step that claims a value the screen does not show fails, and
        // nothing is stored.
        val state = state(weather, chat)
        val result = state.advance(
            StepReport(weather, claimed = mapOf(SlotName("weather") to "25°C 晴")),
            listOf(fact(weatherPkg, "18°C 多云")),
        )
        assertTrue("the contradiction is reported, not carried", result is HandoffResult.Failed)
        assertEquals(CrossAppProblem.SlotAltered, (result as HandoffResult.Failed).problem)
        assertTrue("nothing was verified from it", result.verified.isEmpty())
        assertNull(state.slot(SlotName("weather")))

        // And a step that produced nothing (no claim) is legitimate: the next step is told it has no value.
        val quiet = state(weather, chat)
        val next = quiet.advance(StepReport(weather), emptyList()) as HandoffResult.Next
        assertTrue("the consumer is told the slot has no value", "weather" in next.missingSlots)
    }

    @Test
    fun expiredOrForeignRunSlotUnusable() = runBlocking {
        val state = state(weather, chat)
        state.advance(StepReport(weather, claimed = mapOf(SlotName("weather") to "18°C 多云")), listOf(fact(weatherPkg, "18°C 多云")))

        val fresh = state.slot(SlotName("weather"))!!
        assertTrue("usable right away", fresh.usable(now + 1_000, "run-1"))
        assertFalse("expired after its window", fresh.usable(now + EvidenceSlots.DEFAULT_TTL_MS + 1, "run-1"))
        assertNull("and the state does not offer it", state.slot(SlotName("weather"), now + EvidenceSlots.DEFAULT_TTL_MS + 1))
        assertTrue("nor does the planner view", state.plannerView(now + EvidenceSlots.DEFAULT_TTL_MS + 1).isEmpty())
        assertTrue("verified values drop it too", state.verified(now + EvidenceSlots.DEFAULT_TTL_MS + 1).isEmpty())

        // A fact from another run cannot fill this run's slot.
        val foreign = state.let {
            EvidenceSlots.produce(
                SlotName("weather"), SlotShape.TEXT, "18°C 多云",
                listOf(fact(weatherPkg, "18°C 多云", run = "run-2")), "run-1", now,
            )
        }
        assertNull("a foreign run's observation is not evidence", foreign)
    }

    @Test
    fun plannerViewOmitsUnrelatedSlots() = runBlocking {
        // Two values are known; the next step needs one. The other must not be in its prompt: a location has no
        // business travelling into a chat app.
        val state = state(weather, chat, place)
        state.advance(
            StepReport(weather, claimed = mapOf(SlotName("weather") to "18°C 多云")),
            listOf(fact(weatherPkg, "18°C 多云")),
        )
        // The state is now on the chat step, whose only need is weather.
        val view = state.plannerView()
        assertEquals(mapOf("weather" to "18°C 多云"), view)

        // Produce an unrelated one by hand: the view for the chat step still omits it.
        assertTrue(
            state.refreshSlot(SlotName("place"), SlotShape.TEXT, "12 楼 B 区", listOf(fact("com.eg.maps", "12 楼 B 区"))),
        )
        assertEquals("an unrelated slot stays out of the next request", mapOf("weather" to "18°C 多云"), state.plannerView())
        assertEquals("but it is kept for a step that needs it", 2, state.verified().size)
    }

    @Test
    fun changedRecipientInvalidatesApprovedDraft() = runBlocking {
        val state = state(weather, chat)
        state.advance(StepReport(weather, claimed = mapOf(SlotName("weather") to "18")), listOf(fact(weatherPkg, "18°C 多云")))
        val body = "明天 18°C 多云，记得带伞"
        val draft = state.approveDraft(recipient = "妈妈", body = body)
        assertTrue("the draft as approved is still the draft", state.draftStillApproved(draft, "妈妈", body))

        // The recipient is the one on the card: a different one is a new card, never a silent send.
        assertFalse("another recipient invalidates the approval", state.draftStillApproved(draft, "爸爸", body))
        assertFalse("an edited body invalidates it too", state.draftStillApproved(draft, "妈妈", body + "！"))

        // A re-observation of the *same* value is not a change: the screen was read again (a new stamp) and says
        // the same thing, so the draft the owner approved is still the draft.
        assertTrue(
            state.refreshSlot(
                SlotName("weather"), SlotShape.NUMBER, "18",
                listOf(fact(weatherPkg, "18°C 多云", stamp = "g9")), now,
            ),
        )
        assertTrue("same value, new stamp: still approved", state.draftStillApproved(draft, "妈妈", body))

        // The value changed under the approval (the step looked again and the page now says something else).
        assertTrue(
            state.refreshSlot(
                SlotName("weather"), SlotShape.NUMBER, "25",
                listOf(fact(weatherPkg, "25°C 晴", stamp = "g2")), now,
            ),
        )
        assertFalse("a changed slot value invalidates the approval", state.draftStillApproved(draft, "妈妈", body))
    }
}
