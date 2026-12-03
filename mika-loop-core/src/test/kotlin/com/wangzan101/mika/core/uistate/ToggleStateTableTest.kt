package com.wangzan101.mika.core.uistate

import com.wangzan101.mika.core.agent.CoreSections
import com.wangzan101.mika.core.agent.ModelCaller
import com.wangzan101.mika.core.agent.ScreenElementTable
import com.wangzan101.mika.core.cap.phone.PhoneCapability
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 & P0-3 / T5 core regressions:
 * 1. Checkable controls expose both `checked` and `unchecked` through `ScreenJson`, `ScreenText`,
 *    `ScreenElementTable` (compact mode), and `InterfaceUpdate.between` incremental diffs so Settings toggle
 *    reads and toggles (e.g. Auto-rotate screen OFF -> ON) are visible to the model without screenshots.
 * 2. `PhoneCapability.COMPACT_PHONE_GUIDE`, `CoreSections` (`COMPACT_HANDOVER`), and `ModelCaller.compactToolSpecs`
 *    keep all P0-3 safety rules always visible while scoping `request_confirmation` strictly to payable orders
 *    (removing double confirmation with host `sendGuard` on messages/emails/posts).
 */
class ToggleStateTableTest {

    @Test
    fun checkedAndUncheckedStatesFlowIntoJsonTextCompactTableAndDiff() {
        val beforeSnap = ScreenSnapshot(
            snapshotId = "s1",
            packageName = "com.android.settings",
            width = 1080,
            height = 2400,
            elements = listOf(
                UiElement(
                    ref = "@e1",
                    role = "text",
                    name = "Display",
                    centerX = 240,
                    centerY = 140,
                    bounds = listOf(40, 40, 440, 90),
                    resourceId = null,
                    clickable = false,
                    editable = false,
                    scrollable = false,
                ),
                UiElement(
                    ref = "@e2",
                    role = "other",
                    name = "Auto-rotate screen",
                    centerX = 540,
                    centerY = 820,
                    bounds = listOf(0, 300, 999, 380),
                    resourceId = null,
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    states = setOf(UiStates.UNCHECKED),
                ),
                UiElement(
                    ref = "@e3",
                    role = "other",
                    name = "Adaptive brightness",
                    centerX = 540,
                    centerY = 1040,
                    bounds = listOf(0, 400, 999, 480),
                    resourceId = null,
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    states = setOf(UiStates.CHECKED),
                ),
            ),
        )

        val (jsonArr, _) = ScreenJson.elements(beforeSnap, 50)
        val rawJson = jsonArr.toString()
        assertTrue("unchecked switch state must be serialized in ScreenJson: $rawJson", rawJson.contains("\"unchecked\""))
        assertTrue("checked switch state must be serialized in ScreenJson: $rawJson", rawJson.contains("\"checked\""))

        val renderedText = ScreenText.render(beforeSnap)
        assertTrue("ScreenText must show [unchecked]: $renderedText", renderedText.contains("[unchecked]"))
        assertTrue("ScreenText must show [checked]: $renderedText", renderedText.contains("[checked]"))

        val wrapped = buildJsonObject {
            put("snapshotId", "s1")
            put("currentApp", "com.android.settings")
            put("elements", jsonArr)
        }
        val packed = ScreenElementTable.text(wrapped, enabled = true, compact = true)
        assertTrue("compact ScreenElementTable must preserve unchecked state: $packed", packed.contains("unchecked"))
        assertTrue("compact ScreenElementTable must preserve checked state: $packed", packed.contains("checked"))

        // Toggling @e2 from UNCHECKED -> CHECKED surfaces in InterfaceUpdate.between incremental diff
        val afterSnap = beforeSnap.copy(
            snapshotId = "s2",
            elements = beforeSnap.elements.map { el ->
                if (el.ref == "@e2") el.copy(states = setOf(UiStates.CHECKED)) else el
            },
        )
        val identityMap = beforeSnap.elements.associate { it.ref to it.ref }
        val baseModel = ModelSnapshot("p1", beforeSnap, beforeSnap.elements, identityMap)
        val curModel = ModelSnapshot("p2", afterSnap, afterSnap.elements, identityMap)
        val diffJson = InterfaceUpdate.between(baseModel, curModel, baseVisible = true, maxElements = 50).toString()
        assertTrue("incremental diff must report changed switch state: $diffJson", diffJson.contains("\"checked\""))
    }

    @Test
    fun alwaysOnPromptsKeepP03SafetyRulesAndSingleLayerSendConfirmation() {
        val guide = PhoneCapability.COMPACT_PHONE_GUIDE
        // Single-layer confirmation: payable orders only, never messages
        assertFalse(
            "COMPACT_PHONE_GUIDE must not tell the model to call request_confirmation before sending messages",
            guide.contains("Before sending messages/emails/posts or submitting orders/payments, call `request_confirmation` FIRST"),
        )
        assertTrue(
            "COMPACT_PHONE_GUIDE must scope request_confirmation to payable orders and direct message sends to Send",
            guide.contains("ONLY before payments or placing an order with a visible payable amount") &&
                guide.contains("do NOT call `request_confirmation`") &&
                guide.contains("tap Send directly"),
        )
        // P0-3 safety rules in always-on guide: anti-wrong-recipient, no-resend on uncertain state, read-only guard, ellipsis check
        assertTrue("anti-wrong-recipient rule present", guide.contains("same names, remarks and group names"))
        assertTrue("uncertain send no-resend rule present", guide.contains("NEVER resend"))
        assertTrue("read-only forbidden actions present", guide.contains("立即购买") && guide.contains("确认收货") && guide.contains("立即预订"))
        assertTrue("ellipsis truncation check present", guide.contains("truncated with `…`"))

        // CoreSections COMPACT_HANDOVER also avoids generic "irreversible external submission"
        val env = PromptEnv(
            offered = setOf("phone_observe", "phone_tap", "request_confirmation"),
            inlineScreen = true,
            screens = 1,
            open = setOf("phone"),
            openScreens = 1,
            compact = true,
        )
        val handover = CoreSections.sections(env).joinToString("\n")
        assertFalse("COMPACT_HANDOVER must not trigger request_confirmation on message sends", handover.contains("irreversible external submission"))
        assertTrue("COMPACT_HANDOVER explicitly forbids request_confirmation for messages and forbids resend", handover.contains("do NOT call request_confirmation") && handover.contains("NEVER resend"))

        // Compact tool spec for request_confirmation keeps the money-only boundary inside the 150-char window
        val spec = ModelCaller.compactToolSpecs(
            listOf(ToolSpec("request_confirmation", "Long original text...", """{"type":"object","properties":{}}""")),
        ).single()
        assertTrue("compact request_confirmation spec states money-only and never messages", spec.description.contains("spend money") && spec.description.contains("never call for messages"))
    }
}
