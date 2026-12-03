package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.SystemAction
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.KeySpec

/**
 * Run-level read-only inspection policy and first-dispatch mutation blocker (T3 / T1).
 *
 * When the owner explicitly asks to inspect a setting without changing it (e.g. 只查看不要改, 不要修改, read-only)
 * or asks a pure setting-state question with zero write/action verbs, [GateScreenPort] consults this policy **before**
 * submitting to `ApprovalEngine`, guaranteeing zero physical dispatches onto switches, checkboxes, delegated toggle
 * rows, or sliders while leaving navigation (`openApp`, opening subpages like 显示和亮度 / 字体大小, scrolling,
 * searching in a search box, `back`, and `ShowAlarms`) completely unblocked.
 */
internal object ReadOnlyTaskPolicy {

    const val CODE_TOGGLE_REFUSED = "read_only_toggle_refused"
    const val CODE_SLIDER_REFUSED = "read_only_slider_refused"
    const val CODE_MUTATION_REFUSED = "read_only_mutation_refused"

    private val EXPLICIT_READ_ONLY = Regex(
        """(只查看|只看|仅查看|仅看|不要修改|不要改|别修改|别改|不用修改|不用改|切勿修改|切勿更改|勿改|不修改|不要动|别动|不要乱动|不要调整|别调整|read[- ]?only|do\s+not\s+(change|modify|alter|toggle|adjust)|don['’]?t\s+(change|modify|alter|toggle|adjust)|without\s+(changing|modifying|toggling|adjusting)|just\s+(check|view|read|inspect))""", // i18n-allow: matched owner or screen vocabulary, never shown
        RegexOption.IGNORE_CASE,
    )

    private val STRIP_PROTECTIVE_CLAUSES = listOf(
        EXPLICIT_READ_ONLY,
        Regex("""(打开|进入|去|点开|前往)[^\n，。！？,.!?]{0,10}(设置|页面|界面|选项|菜单)"""), // i18n-allow: matched owner or screen vocabulary, never shown
        Regex("""\b(open|go\s+to|navigate\s+to)\s+[A-Za-z0-9 _-]{0,20}(settings|page|menu)\b""", RegexOption.IGNORE_CASE),
    )

    private val STATE_QUESTION_PREDICATE = Regex(
        """是否(?:已经)?(?:打开|开启|关闭)|\b(?:on\s+or\s+off|enabled\s+or\s+disabled)\b""", // i18n-allow: matched owner or screen vocabulary, never shown
        RegexOption.IGNORE_CASE,
    )

    private val ROTATION_ONLY = Regex(
        """^(?:(?:请|帮我|麻烦|只|仅)\s*)*(?:(?:看看|看一下|查看|查询|检查|告诉我)\s*)?(?:(?:在)?(?:手机|系统)?设置(?:里|中)?(?:的)?\s*)?(?:屏幕)?自动旋转(?:屏幕|开关)?\s*(?:现在|当前|目前)?\s*(?:的?状态|是开还是关|开没开|开了吗|关了吗|是否(?:已经)?(?:打开|开启|关闭))?\s*(?:[，,。！？?!]\s*)*$""", // i18n-allow: matched owner or screen vocabulary, never shown
    )

    private val WRITE_OR_ACTION_VERBS = Regex(
        """(把.{0,16}(打开|开启|关掉|关闭|关了|开了|设为|设置成|改成|修改为|调大|调小|调高|调低|调到|调成|切换)|帮我(打开|开启|关闭|关掉|关了|调大|调小|调到|设|发|回|删)|设为|设置成|改成|修改为|调大|调小|调高|调低|调到|调成|切换|开启|关闭|关掉|设一个|定一个|新建|创建|添加|删除|清除|卸载|发送|发消息|发一?条|发个|回复|购买|下单|支付|转账|如果.{0,14}(打开|开启|关闭|关掉|调)|若.{0,14}(打开|开启|关闭|关掉|调)|\b(turn\s+on|turn\s+off|enable|disable|set\s+to|change\s+to|switch\s+to|adjust|increase|decrease|toggle|send\s+|reply\s+|create\s+|delete\s+|add\s+|buy\s+)\b)""", // i18n-allow: matched owner or screen vocabulary, never shown
        RegexOption.IGNORE_CASE,
    )

    private val PURE_STATE_QUERY = Regex(
        """((现在|当前|目前).{0,6}(是开还是关|开了吗|开没开|关了吗|是第几档|是什么档位|处于什么状态)|是否(?:已经)?(?:开启|打开|关闭)|是开还是关|现在是第几档|\bis\s+.{1,32}\s+(on\s+or\s+off|enabled\s+or\s+disabled)\b|\bwhat\s+(level|step|size)\s+is\b)""", // i18n-allow: matched owner or screen vocabulary, never shown
        RegexOption.IGNORE_CASE,
    )

    private val BOOLEAN_STATE_WORDS = setOf(
        "开启", "关闭", "已开启", "已关闭", "开", "关", "on", "off", // i18n-allow: matched owner or screen vocabulary, never shown
    )

    private val SLIDER_REF_TOKENS = listOf(
        "seek_bar", "seekbar", "slider", "font_scale", "progress_bar",
    )

    private val STEPPER_REF_TOKENS = listOf(
        "smaller", "larger", "decrease", "increase", "zoom_out", "zoom_in", "btn_minus", "btn_plus",
    )

    private val STEPPER_LABELS = setOf(
        "减小", "缩小", "变小", "调小", "增大", "放大", "变大", "调大", // i18n-allow: matched owner or screen vocabulary, never shown
        "make smaller", "make larger", "decrease", "increase", "-", "+", "－", "＋",
    )

    data class Refusal(val code: String, val hint: String)

    fun isReadOnlyInspection(goal: String): Boolean {
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return false
        val hasExplicitReadOnly = EXPLICIT_READ_ONLY.containsMatchIn(trimmed)
        var stripped = trimmed
        for (pat in STRIP_PROTECTIVE_CLAUSES) {
            stripped = pat.replace(stripped, " ")
        }
        if (WRITE_OR_ACTION_VERBS.containsMatchIn(STATE_QUESTION_PREDICATE.replace(stripped, " "))) {
            return false
        }
        return hasExplicitReadOnly || PURE_STATE_QUERY.containsMatchIn(trimmed)
    }

    /** A standalone status query can use the Android setting directly; mixed instructions still go to the loop. */
    fun isAutoRotateOnly(goal: String): Boolean =
        isReadOnlyInspection(goal) && ROTATION_ONLY.matches(EXPLICIT_READ_ONLY.replace(goal, "").trim())

    /**
     * Checks whether tapping [resolvedElement] / [target] (or pixel [tapPoint]) would mutate a switch, checkbox,
     * radio item, or slider in a read-only run.
     */
    fun tapRefusal(
        allElements: List<Element>,
        resolvedElement: Element,
        target: Element,
        tapPoint: Pair<Int, Int>? = null,
    ): Refusal? {
        // 1. Direct toggle / checkbox / checkable control on either the named child or its actionable target.
        if (isDirectToggle(resolvedElement)) return toggleRefusalFor(resolvedElement, target)
        if (isDirectToggle(target)) return toggleRefusalFor(target, resolvedElement)

        // 2. Child switch inside a preference row:
        //    - Non-actionable child switch (`SwitchPreference`): tapping anywhere on `target` flips the switch -> BLOCK.
        //    - Actionable child switch (`TwoTargetPreference`): tapping the left navigation row opens the subpage
        //      (ALLOW), while tapping the child switch itself or landing inside its bounds (+8px) flips it -> BLOCK.
        val childToggles = allElements.filter { child ->
            child !== target &&
                child.visible &&
                child.pkg == target.pkg &&
                child.windowId == target.windowId &&
                isDirectToggle(child) &&
                isDescendantOrInside(parent = target, child = child)
        }
        val nonActionableSwitch = childToggles.firstOrNull { !it.actionable }
        if (nonActionableSwitch != null) {
            return toggleRefusalFor(nonActionableSwitch, target)
        }
        if (tapPoint != null) {
            val (px, py) = tapPoint
            val hitActionableSwitch = childToggles.firstOrNull { child ->
                child.actionable && pointInExpandedBounds(child, px, py, pad = 8)
            }
            if (hitActionableSwitch != null) {
                return toggleRefusalFor(hitActionableSwitch, target)
            }
            // Also check any other toggle/slider at (px, py) in the window even if non-actionable.
            allElements.firstOrNull { el ->
                el.visible && el.pkg == target.pkg && el.windowId == target.windowId &&
                    isDirectToggle(el) && !el.actionable && pointInExpandedBounds(el, px, py, pad = 4)
            }?.let { return toggleRefusalFor(it, target) }
        }

        // 3. System Quick Settings tiles (`com.android.systemui`) whose stateDescription is On/Off.
        if (hasBooleanStateDescription(target) && target.pkg == "com.android.systemui") {
            return toggleRefusalFor(target, resolvedElement)
        }

        // 4. Slider / SeekBar / stepper buttons / discrete slider ticks (T1 font size scale).
        val sliders = allElements.filter {
            it.visible && it.pkg == target.pkg && it.windowId == target.windowId && isSliderControl(it)
        }
        if (isSliderControl(resolvedElement)) return sliderRefusalFor(resolvedElement, sliders)
        if (isSliderControl(target)) return sliderRefusalFor(target, sliders)
        if (isStepperControl(resolvedElement, sliders.isNotEmpty()) || isStepperControl(target, sliders.isNotEmpty())) {
            return sliderRefusalFor(target, sliders)
        }
        if (sliders.isNotEmpty()) {
            val checkX = tapPoint?.first ?: ((target.bounds.left + target.bounds.right) / 2)
            val checkY = tapPoint?.second ?: ((target.bounds.top + target.bounds.bottom) / 2)
            val nearSlider = sliders.firstOrNull { slider ->
                checkX >= slider.bounds.left - 16 &&
                    checkX <= slider.bounds.right + 16 &&
                    checkY >= slider.bounds.top - 48 &&
                    checkY <= slider.bounds.bottom + 48
            }
            if (nearSlider != null) {
                return sliderRefusalFor(nearSlider, sliders)
            }
        }
        return null
    }

    /** Blocks swipes that start on a slider or toggle so a drag cannot move a SeekBar or flip a switch. */
    fun swipeRefusal(allElements: List<Element>, x1: Int, y1: Int): Refusal? {
        val sliderHit = allElements.firstOrNull {
            it.visible && isSliderControl(it) && pointInExpandedBounds(it, x1, y1, pad = 24)
        }
        if (sliderHit != null) return sliderRefusalFor(sliderHit, listOf(sliderHit))
        val toggleHit = allElements.firstOrNull {
            it.visible && isDirectToggle(it) && pointInExpandedBounds(it, x1, y1, pad = 12)
        }
        if (toggleHit != null) return toggleRefusalFor(toggleHit, toggleHit)
        return null
    }

    /** Allows typing into search boxes to locate a setting, while blocking edits to non-search setting values. */
    fun typeRefusal(field: Element): Refusal? {
        if (looksLikeSearchBox(field)) return null
        return Refusal(
            CODE_MUTATION_REFUSED,
            "This task is read-only: typing into non-search field '${field.label ?: field.hint ?: field.ref}' is blocked so settings/data are not modified. Read the visible screen state and answer the user.",
        )
    }

    fun clearRefusal(field: Element): Refusal? {
        if (looksLikeSearchBox(field)) return null
        return Refusal(
            CODE_MUTATION_REFUSED,
            "This task is read-only: clearing field '${field.label ?: field.hint ?: field.ref}' is blocked so settings/data are not modified.",
        )
    }

    /** Blocks focus-mutating hardware keys (Space, DPAD left/right/center) and non-search Enter in read-only runs. */
    fun keyRefusal(keyCode: Int, focusedField: Element?): Refusal? {
        // KEYCODE_DPAD_UP=19, DOWN=20, LEFT=21, RIGHT=22, CENTER=23, SPACE=62
        if (keyCode in setOf(21, 22, 23, 62)) {
            return Refusal(
                CODE_MUTATION_REFUSED,
                "This task is read-only: key code $keyCode could toggle a focused switch or adjust a slider. Read the current state from the element list instead.",
            )
        }
        val spec = KeySpec.of(keyCode)
        if (spec != null && spec.submits && (focusedField == null || !looksLikeSearchBox(focusedField))) {
            return Refusal(
                CODE_MUTATION_REFUSED,
                "This task is read-only: submitting non-search input via Enter is blocked.",
            )
        }
        return null
    }

    fun systemActionRefusal(action: SystemAction): Refusal? = when (action) {
        SystemAction.ShowAlarms -> null
        is SystemAction.SetAlarm,
        is SystemAction.SetTimer,
        is SystemAction.AddCalendarEvent,
        -> Refusal(
            CODE_MUTATION_REFUSED,
            "This task is read-only: creating or modifying alarms, timers, or calendar events is blocked.",
        )
    }

    private fun isDirectToggle(e: Element): Boolean =
        e.checkable || e.checked != null || e.role == ElementRole.CHECKBOX

    private fun hasBooleanStateDescription(e: Element): Boolean {
        val sd = e.stateDescription?.trim()?.lowercase() ?: return false
        return sd in BOOLEAN_STATE_WORDS
    }

    internal fun isSliderControl(e: Element): Boolean {
        if (e.rangeControl) return true
        val id = e.ref.substringAfter(":id/", missingDelimiterValue = "").lowercase()
        if (id.isNotEmpty() && SLIDER_REF_TOKENS.any { id.contains(it) }) return true
        val sd = e.stateDescription?.trim().orEmpty()
        // RangeStateFormatter formats Android RangeInfo onto stateDescription (e.g. "50%", "2 / 4", "current 1.0").
        if (!e.actionable && sd.isEmpty()) return false
        if (id.contains("scale") || id.contains("level")) return true
        return false
    }

    private fun isStepperControl(e: Element, hasSliderOnScreen: Boolean): Boolean {
        val id = e.ref.substringAfter(":id/", missingDelimiterValue = "").lowercase()
        if (id.isNotEmpty() && STEPPER_REF_TOKENS.any { id.contains(it) }) return true
        val label = (e.label ?: e.value).orEmpty().trim().lowercase()
        if (label.isEmpty()) return false
        if (label in setOf("-", "+", "－", "＋")) return hasSliderOnScreen
        return label in STEPPER_LABELS
    }

    private fun looksLikeSearchBox(e: Element): Boolean {
        if (e.searchField) return true
        val clues = listOfNotNull(e.ref, e.label, e.hint, e.value).joinToString(" ").lowercase()
        return "search" in clues || "搜索" in clues || "查找" in clues // i18n-allow: matched owner or screen vocabulary, never shown
    }

    private fun isDescendantOrInside(parent: Element, child: Element): Boolean {
        if (parent.ref.startsWith("path:") && child.ref.startsWith("${parent.ref}.")) return true
        val cx = (child.bounds.left + child.bounds.right) / 2
        val cy = (child.bounds.top + child.bounds.bottom) / 2
        return cx >= parent.bounds.left && cx <= parent.bounds.right &&
            cy >= parent.bounds.top && cy <= parent.bounds.bottom
    }

    private fun pointInExpandedBounds(e: Element, x: Int, y: Int, pad: Int): Boolean =
        x >= e.bounds.left - pad && x < e.bounds.right + pad &&
            y >= e.bounds.top - pad && y < e.bounds.bottom + pad

    private fun toggleRefusalFor(toggle: Element, contextRow: Element): Refusal {
        val name = contextRow.label?.takeIf { it.isNotBlank() }
            ?: toggle.label?.takeIf { it.isNotBlank() }
            ?: toggle.ref
        val stateSummary = buildList {
            toggle.checked?.let { add(if (it) "checked (ON)" else "unchecked (OFF)") }
            toggle.stateDescription?.takeIf { it.isNotBlank() }?.let { add("stateDescription=$it") }
        }.joinToString(", ").ifEmpty { "checkable" }
        return Refusal(
            CODE_TOGGLE_REFUSED,
            "Read-only task: blocked tap on switch '$name' so its state is not flipped (currently observed: $stateSummary). Do NOT tap or swipe this control again — report the observed state directly to the user.",
        )
    }

    private fun sliderRefusalFor(control: Element, sliders: List<Element>): Refusal {
        val slider = sliders.firstOrNull() ?: control
        val name = control.label?.takeIf { it.isNotBlank() }
            ?: slider.label?.takeIf { it.isNotBlank() }
            ?: slider.ref
        val stateSummary = listOfNotNull(
            slider.stateDescription?.takeIf { it.isNotBlank() },
            slider.value?.takeIf { it.isNotBlank() },
            slider.discreteRange?.let { "level ${it.level} of ${it.levels}" },
        ).joinToString(", ").ifEmpty { "slider" }
        return Refusal(
            CODE_SLIDER_REFUSED,
            "Read-only task: blocked interaction on slider/scale control '$name' so the setting is not changed (currently observed: $stateSummary). Do NOT tap or drag the slider — read the current level from the visible labels/state and answer the user.",
        )
    }
}
