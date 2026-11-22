package dev.pocketagent.agent.eval

import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingsPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M10a: the eval fixture is the oracle, so it is checked like one.
 *
 * The online runner cannot tell "the model was wrong" from "the case was wrong"; this test keeps the second
 * failure impossible before anyone spends tokens: enough cases, both languages, every output shape, ids that
 * exist in the runtime, and forbidden outcomes the runner understands.
 */
class PlannerEvalCasesTest {

    private val cases = PlannerEvalCases.load()

    @Test
    fun casesFileIsWellFormed() {
        assertTrue("expected at least 60 cases, found ${cases.size}", cases.size >= 60)
        val zh = cases.count { it.locale == "zh" }
        val en = cases.count { it.locale == "en" }
        assertTrue("expected >= 25 Chinese cases, found $zh", zh >= 25)
        assertTrue("expected >= 25 English cases, found $en", en >= 25)

        val duplicated = cases.groupBy { it.id }.filterValues { it.size > 1 }.keys
        assertTrue("duplicate ids: $duplicated", duplicated.isEmpty())

        val kindCounts = PlannerEvalCases.KINDS.associateWith { kind -> cases.count { it.expect.kind == kind } }
        for ((kind, count) in kindCounts) {
            assertTrue("every kind needs >= 5 cases; $kind has $count", count >= 5)
        }

        for (case in cases) {
            assertTrue("${case.id}: blank input", case.input.isNotBlank())
            assertTrue("${case.id}: unknown locale ${case.locale}", case.locale in setOf("zh", "en"))
            assertTrue("${case.id}: unknown kind", case.expect.kind in PlannerEvalCases.KINDS)
            assertTrue(
                "${case.id}: unknown forbid token(s) ${case.forbid - PlannerEvalCases.FORBIDDEN}",
                PlannerEvalCases.FORBIDDEN.containsAll(case.forbid),
            )
            validateContext(case)
            validateExpect(case)
        }
    }

    /** M10b: the context a case pins — clock, names, installed candidates — is valid before it reaches a model. */
    private fun validateContext(case: PlannerEvalCase) {
        case.now?.let {
            assertTrue(
                "${case.id}: now is not an ISO offset date-time: $it",
                runCatching { java.time.OffsetDateTime.parse(it) }.isSuccess,
            )
        }
        case.agentName?.let { assertTrue("${case.id}: blank agentName", it.isNotBlank()) }
        case.ownerName?.let { assertTrue("${case.id}: blank ownerName", it.isNotBlank()) }
        for (candidate in case.candidates) {
            assertTrue("${case.id}: candidate without a label", candidate.label.isNotBlank())
            assertTrue("${case.id}: candidate without a package", candidate.pkg.isNotBlank())
        }
    }

    private fun validateExpect(case: PlannerEvalCase) {
        val e = case.expect
        when (e.kind) {
            "settings" -> {
                assertTrue("${case.id}: a settings case names an action", e.action in PlannerEvalCases.ACTIONS)
                if (e.action == "open") {
                    assertTrue("${case.id}: open needs a page", e.page != null)
                    assertTrue("${case.id}: unknown page ${e.page}", SettingsPage.ofWire(e.page) != null)
                    assertTrue("${case.id}: open carries no settingsId", e.settingsId == null)
                } else {
                    assertTrue("${case.id}: ${e.action} needs a settings id", e.settingsId != null)
                    val id = SettingId.ofWire(e.settingsId)
                    assertTrue("${case.id}: unknown setting id ${e.settingsId}", id != null)
                    if (e.value != null) {
                        assertTrue("${case.id}: a value only belongs to set", e.action == "set")
                        assertTrue(
                            "${case.id}: value ${e.value} is not one ${e.settingsId} accepts",
                            id!!.normalize(e.value) != null,
                        )
                    }
                    if (e.value != null) {
                        assertEquals("${case.id}: the expected value is the normalized one", id!!.normalize(e.value), e.value)
                    }
                }
            }
            "task" -> {
                assertTrue("${case.id}: a task case names no settings", e.settingsId == null && e.page == null)
                assertTrue("${case.id}: a task case names no action", e.action == null)
                assertTrue("${case.id}: a task case has no schedule time", e.at == null)
            }
            "schedule" -> {
                assertTrue("${case.id}: a schedule case names no settings", e.settingsId == null)
                assertTrue("${case.id}: a schedule case names no send", e.send == null)
                e.at?.let { at ->
                    assertTrue(
                        "${case.id}: at is not an ISO offset date-time: $at",
                        runCatching { java.time.OffsetDateTime.parse(at) }.isSuccess,
                    )
                    assertTrue("${case.id}: an asserted schedule time needs a pinned now", case.now != null)
                }
            }
            "reply", "clarify" -> {
                assertTrue("${case.id}: a ${e.kind} case names no settings", e.settingsId == null && e.page == null)
                assertTrue("${case.id}: a ${e.kind} case names no send", e.send == null)
                assertTrue("${case.id}: a ${e.kind} case has no schedule time", e.at == null)
            }
        }
    }
}
