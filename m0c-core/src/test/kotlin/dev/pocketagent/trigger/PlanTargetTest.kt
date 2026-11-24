package dev.pocketagent.trigger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/*
 * TOOLS-1124 §3: a plan may name the app it belongs to.
 *
 * Mika keys a scheduled task to an app by carrying the plan's own `package` through the editor
 * (core/src/main/kotlin/com/wangzan101/mika/core/trigger/PlanEditor.kt, Apache-2.0, commit 6408516c). Here the field
 * is nullable rather than empty-string, because "no app" is a reminder or a settings task and must not look like a
 * plan whose package failed to resolve.
 *
 * The codec rule is the one that matters for old data: a document written before this field existed has no
 * `targetPkg` key, and [TriggerCodec] must read it as null instead of dropping the plan.
 */
class PlanTargetTest {

    private val now = 1_800_000_000_000L
    private val zone = "Asia/Shanghai"

    private fun plan(target: String? = null) = TriggerDefinition(
        id = "plan-1",
        threadId = "thread-1",
        goal = "check the order",
        nextAtMs = now,
        calendarTime = "09:00",
        calendarZone = zone,
        targetPkg = target,
    )

    @Test
    fun aPlanWithoutAnAppRoundTripsAsNull() {
        val text = TriggerCodec.encode(TriggerSnapshot(listOf(plan()), emptyList()))
        val back = TriggerCodec.decode(text)!!.triggers.single()

        assertNull(back.targetPkg)
    }

    @Test
    fun aPlanWithAnAppKeepsItAcrossTheCodec() {
        val text = TriggerCodec.encode(TriggerSnapshot(listOf(plan("com.tencent.mm")), emptyList()))
        val back = TriggerCodec.decode(text)!!.triggers.single()

        assertEquals("com.tencent.mm", back.targetPkg)
    }

    @Test
    fun aDocumentWrittenBeforeThisFieldExistedStillReads() {
        // Exactly the shape the shipped build wrote: no `targetPkg` key at all. A dropped plan here would be the
        // owner's schedules disappearing on upgrade.
        val old = """
            {"version":1,"triggers":[{"id":"plan-1","threadId":"thread-1","goal":"check the order",
            "nextAtMs":$now,"calendarTime":"09:00","calendarZone":"$zone","calendarDays":[],
            "notifyWhen":"becomes_met","source":"Model"}],"windows":[]}
        """.trimIndent()

        val back = TriggerCodec.decode(old)!!.triggers.single()

        assertEquals("plan-1", back.id)
        assertNull(back.targetPkg)
        assertEquals("09:00", back.calendarTime)
    }

    @Test
    fun aMalformedPackageIsRefusedRatherThanStored() {
        // The field reaches an `am start`: a value with a slash or a space is not a package id, and storing it would
        // turn a typo into a run that fails at launch, hours later, where nobody connects it to this edit.
        assertFailsWith<IllegalArgumentException> { plan("com.tencent.mm/.ui.LauncherUI") }
        assertFailsWith<IllegalArgumentException> { plan("com tencent") }
        assertFailsWith<IllegalArgumentException> { plan("com.tencent.mm\n") }
    }

    @Test
    fun aBlankPackageIsRefusedHereBecauseTheDraftMapsItToNull() {
        // The editor's "no app" reaches the save path as an empty string; PlanDraft converts it to null before a
        // plan is built, so a "" here can only be a caller that skipped the editor. Refusing it keeps "no app" and
        // "an app with an empty id" from ever being the same stored value.
        assertFailsWith<IllegalArgumentException> { plan("") }
    }
}
