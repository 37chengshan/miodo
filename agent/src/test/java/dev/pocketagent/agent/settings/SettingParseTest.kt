package dev.pocketagent.agent.settings

import dev.pocketagent.agent.PlannerJson
import dev.pocketagent.llm.StopReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M04: every settings proposal is read by the runtime's rules, not the model's.
 *
 * The cases here are the ones that decide whether a sentence becomes a write: an unknown id, a value the store
 * does not accept, or a shape this app never promised all end as [SettingsRequest.Clarify] — one question, zero
 * writes. A valid rename is the only case that becomes a change.
 */
class SettingParseTest {

    private fun parse(json: String): SettingsRequest =
        SettingsJson.parse(JSONObject(json).optJSONObject("settings")!!)

    private fun clarifications(json: String): SettingsRequest.Clarify =
        parse(json) as? SettingsRequest.Clarify ?: error("expected a Clarify for $json, got ${parse(json)}")

    @Test
    fun aValidRenameIsExactlyOneChange() {
        val request = parse("""{"settings":{"action":"set","id":"persona.agentName","value":" 澄闪 "}}""")
        val change = (request as SettingsRequest.Set).change
        assertEquals(SettingId.AgentName, change.id)
        assertEquals("the value is trimmed", "澄闪", change.value)
        assertEquals("a set is not a clear", false, change.clears)
    }

    @Test
    fun theOwnerNameHasItsOwnId() {
        val request = parse("""{"settings":{"action":"set","id":"persona.ownerName","value":"小橘"}}""")
        val change = (request as SettingsRequest.Set).change
        assertEquals(SettingId.OwnerName, change.id)
        assertEquals("小橘", change.value)
    }

    @Test
    fun anEmptyNameIsTheDeliberateClear() {
        val request = parse("""{"settings":{"action":"set","id":"persona.ownerName","value":""}}""")
        val change = (request as SettingsRequest.Set).change
        assertEquals(SettingId.OwnerName, change.id)
        assertTrue("empty is how a name goes back to default", change.clears)
    }

    @Test
    fun aNameIsNormalisedToNfc() {
        // e + combining acute is one character on screen and a different byte sequence in the store.
        val request = parse("""{"settings":{"action":"set","id":"persona.agentName","value":"Cafe\u0301"}}""")
        assertEquals("Café", (request as SettingsRequest.Set).change.value)
    }

    @Test
    fun unknownSettingIsAQuestion() {
        clarifications("""{"settings":{"action":"set","id":"device.volume","value":"30"}}""")
    }

    @Test
    fun overlongNameIsAQuestion() {
        clarifications("""{"settings":{"action":"set","id":"persona.agentName","value":"${"名".repeat(21)}"}}""")
        // Exactly the limit is still accepted.
        val ok = parse("""{"settings":{"action":"set","id":"persona.agentName","value":"${"名".repeat(20)}"}}""")
        assertEquals(20, (ok as SettingsRequest.Set).change.value.length)
    }

    @Test
    fun controlCharactersAreAQuestion() {
        clarifications("""{"settings":{"action":"set","id":"persona.agentName","value":"澄\u0007闪"}}""")
        clarifications("""{"settings":{"action":"set","id":"persona.ownerName","value":"小\n橘"}}""")
    }

    @Test
    fun themeMustBeOneOfThree() {
        clarifications("""{"settings":{"action":"set","id":"appearance.theme","value":"blue"}}""")
        // Case and surrounding spaces are normalised; the meaning is not guessed.
        val ok = parse("""{"settings":{"action":"set","id":"appearance.theme","value":" Dark "}}""")
        assertEquals("dark", (ok as SettingsRequest.Set).change.value)
    }

    @Test
    fun fpsMustBeAnExistingChoice() {
        clarifications("""{"settings":{"action":"set","id":"live.fps","value":"45"}}""")
        clarifications("""{"settings":{"action":"set","id":"live.fps","value":"60.0"}}""")
        val ok = parse("""{"settings":{"action":"set","id":"live.fps","value":"120"}}""")
        assertEquals("120", (ok as SettingsRequest.Set).change.value)
    }

    @Test
    fun aQueryNeedsOneToTwelveKnownIds() {
        val request = parse("""{"settings":{"action":"get","ids":["live.fps","persona.agentName","live.fps"]}}""")
        assertEquals("duplicates collapse", setOf(SettingId.LiveFps, SettingId.AgentName), (request as SettingsRequest.Get).ids)
        clarifications("""{"settings":{"action":"get","ids":[]}}""")
        clarifications("""{"settings":{"action":"get","ids":[${(1..13).joinToString(",") { "\"persona.agentName\"" }}]}}""")
        clarifications("""{"settings":{"action":"get","ids":["nope"]}}""")
    }

    @Test
    fun navigationOnlyAcceptsTheKnownPages() {
        val open = parse("""{"settings":{"action":"open","page":"model"}}""")
        assertEquals(SettingsPage.Model, (open as SettingsRequest.Open).page)
        clarifications("""{"settings":{"action":"open","page":"network"}}""")
    }

    @Test
    fun aShapeThisAppNeverPromisedIsAQuestion() {
        clarifications("""{"settings":{"action":"batch"}}""")
        clarifications("""{"settings":{"id":"persona.agentName","value":"澄闪"}}""")
        clarifications("""{"settings":{"action":"set","id":"persona.agentName"}}""")
        clarifications("""{"settings":{"action":"set","value":"澄闪"}}""")
    }

    /**
     * The planner's own parser: a settings object must not be forced through the task shape (which would have
     * failed with "missing title"), and must not be read as one either.
     */
    @Test
    fun thePlannerParsesSettingsBeforeATaskShapeIsRequired() {
        val plan = PlannerJson.parse(
            """{"settings":{"action":"set","id":"persona.agentName","value":"澄闪"}}""",
            StopReason.EndTurn,
            dev.pocketagent.agent.PlanContext(),
        )
        val change = (plan.settings as SettingsRequest.Set).change
        assertEquals(SettingId.AgentName, change.id)
        assertEquals("", plan.pkg)
        assertNull("no schedule", plan.schedule)
    }
}
