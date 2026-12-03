package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.observedElement

/**
 * Reads approval/verification facts out of an [Observation]. The conversation
 * title is app-specific ([recipientRef]); "first TextView" is never used.
 */
object ObservationFacts {

    /**
     * What "the same screen" means for the loop's stall and identical-read detectors (b20 item 5).
     *
     * The labels and the window were the whole story, so flipping a switch changed nothing: the same rows with the
     * same text looked like a screen that had not moved, and the loop called it "no change" right after the tap that
     * changed it. State is now part of the signature — and only state, never refs or bounds, which are re-minted per
     * capture and would make every read look different.
     *
     * Shared by `DisplayAgentLoop` and `DisplayRun` on purpose: two copies of this rule would drift, and the one that
     * drifted would be the one deciding whether the phone is stuck.
     */
    fun screenSignature(observation: dev.pocketagent.contracts.Observation): String {
        val window = foregroundWindow(observation)
        val parts = observation.elements.filter { it.visible }.joinToString("\u0001") { el ->
            "${el.role}:${el.label}:${el.checked}:${el.selected}:${el.enabled}:${el.focused}:${el.stateDescription}:${el.discreteRange?.current}"
        }
        return "${window?.pkg}/${window?.windowId}/${observation.blockedApp}/$parts"
    }

    fun foregroundWindow(observation: Observation): Window? =
        observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && !it.ownedByUs
        }

    fun foregroundPackage(observation: Observation): String? =
        foregroundWindow(observation)?.pkg

    /**
     * Shared weak-tree OCR admission predicate used by both [ApprovalEngine] and `OcrObservation`/`ScreenObservationMedia`.
     *
     * Allows OCR enrichment when the tree is empty or contains at most 2 unlabeled/empty decorative nodes.
     */
    fun isWeakTreeForOcr(observation: Observation): Boolean =
        !observation.blockedApp && (
            observation.elements.isEmpty() ||
                (observation.elements.size <= 2 &&
                    observation.elements.none { !it.label.isNullOrBlank() || !it.value.isNullOrBlank() })
            )

    /** Canonical SHA-256 identity hash of the foreground window for [dev.pocketagent.contracts.ApprovalContract.GenericSensitiveAction]. */
    fun windowIdentityHash(observation: Observation): String {
        val window = foregroundWindow(observation)
        val canonical = if (window == null) {
            "none:${observation.displayId}"
        } else {
            "pkg=${window.pkg};win=${window.windowId};act=${window.activity.orEmpty()};disp=${window.displayId}"
        }
        return EffectDigests.sha256(canonical)
    }

    /**
     * Checks whether the target [WindowType.APPLICATION] window is occluded by any window stacked above it
     * (system dialogs, accessibility overlays, owned windows, another app window, or an overlapping IME).
     */
    fun isTargetWindowOccluded(
        observation: Observation,
        targetPkg: String,
        targetWindowId: Int,
        targetBounds: dev.pocketagent.contracts.Bounds? = null,
    ): Boolean {
        if (observation.windows.isEmpty()) return false
        val fw = foregroundWindow(observation) ?: return true
        if (fw.pkg != targetPkg || fw.ownedByUs) return true
        if (targetWindowId > 0 && fw.windowId != targetWindowId) return true
        val fwIndex = observation.windows.lastIndexOf(fw)
        if (fwIndex < 0) return true
        for (i in (fwIndex + 1) until observation.windows.size) {
            val above = observation.windows[i]
            when (above.type) {
                WindowType.SYSTEM,
                WindowType.ACCESSIBILITY_OVERLAY,
                WindowType.APPLICATION,
                -> return true
                WindowType.INPUT_METHOD -> {
                    val imeBounds = above.bounds
                    if (imeBounds == null || targetBounds == null || SensitivityRules.intersects(imeBounds, targetBounds)) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private val HEADER_CHROME = setOf(
        "\u5FAE\u4FE1", "\u5FAE\u804A", "\u901A\u8BAF\u5F55", "\u53D1\u73B0", "\u6211", "\u8FD4\u56DE",
        "\u66F4\u591A", "\u2026", "...", "\u804A\u5929\u4FE1\u606F", "+", "\u641C\u7D22", "\u5173\u95ED\u641C\u7D22",
    )
    private val HEADER_CLOCK = Regex("^\\d{1,2}:\\d{2}$")
    private val HEADER_UNREAD = Regex("^[(（\\[]\\s*\\d+\\s*[)）\\]]\\s*")
    private val HEADER_NAV_LABELS = setOf("返回", "向上导航", "更多", "聊天信息", "back", "navigate up", "more options")
    private val HEADER_NAV_IDS = setOf("back", "back_button", "up", "toolbar_back", "navigate_up", "more", "menu")

    /**
     * Unambiguous top-band conversation header candidates when a visible message composer is on screen.
     *
     * Used as a fail-closed fallback only when an app's conversation title carries no fixed `:id/title` view id
     * (such as third-party chat apps with anonymous `path:` headers or tree-mode WeChat). Zero or multiple
     * candidates never resolve a recipient.
     */
    fun topBandTitleCandidates(observation: Observation, pkg: String): List<Element> {
        val composer = inputElement(observation, pkg) ?: return emptyList()
        if (composer.searchField) return emptyList()
        val visible = observation.elements.filter {
            it.pkg == pkg && it.windowId == composer.windowId && it.visible && !it.sensitive
        }
        if (visible.isEmpty()) return emptyList()
        val top = visible.minOf { it.bounds.top }
        val bottom = visible.maxOf { it.bounds.bottom }
        val left = visible.minOf { it.bounds.left }
        val right = visible.maxOf { it.bounds.right }
        val height = (bottom - top).coerceAtLeast(1)
        val width = (right - left).coerceAtLeast(1)
        // Exclude top-bar search pages where the only input sits in the header band while another row sits much lower.
        if (height >= 240 && composer.bounds.bottom <= top + (height * 0.22).toInt()) {
            return emptyList()
        }
        val band = top + (height * if (pkg == "com.tencent.mm") 0.10 else 0.14).toInt()
        // Scrollable message containers below the header start mark the conversation body, never the title bar.
        val bodyScrollers = visible.filter {
            it.scrollable &&
                it.bounds.top > top &&
                (it.bounds.bottom - it.bounds.top) >= height / 4
        }
        // Toolbar back/up/menu navigation affordance in the top bar: when present (even if ScrollView has <=3 short
        // bubbles and is non-scrollable, as in benchchat), header titles/subtitles start above nav.bounds.bottom,
        // whereas body bubbles sit strictly below the toolbar button row.
        val navMaxTop = top + maxOf(48, (height * 0.08).toInt())
        val navButtons = visible.filter { el ->
            val h = el.bounds.bottom - el.bounds.top
            el.actionable &&
                el.role != ElementRole.EDIT_TEXT &&
                (el.label?.trim()?.lowercase() in HEADER_NAV_LABELS ||
                    el.ref.substringAfter(":id/", "").lowercase() in HEADER_NAV_IDS) &&
                h > 0 &&
                h <= height / 3 &&
                el.bounds.top <= navMaxTop &&
                (el.bounds.left <= left + width / 4 || el.bounds.right >= right - width / 4)
        }
        val toolbarBottom = navButtons.maxOfOrNull { it.bounds.bottom }
        return visible.filter { el ->
            val clean = el.label.orEmpty().replace(HEADER_UNREAD, "").trim()
            val insideBodyScroller = bodyScrollers.any { scroller ->
                (scroller.ref.startsWith("path:") && el.ref.startsWith("${scroller.ref}.")) ||
                    (el.bounds.top >= scroller.bounds.top && el.bounds.bottom <= scroller.bounds.bottom)
            }
            val geometryOk = if (pkg == "com.tencent.mm" && observation.channel != "ocr") {
                el.bounds.left >= left + (width * 0.15).toInt() &&
                    el.bounds.right <= right - (width * 0.05).toInt()
            } else {
                true
            }
            el.role == ElementRole.TEXT &&
                (!el.actionable || toolbarBottom != null) &&
                !insideBodyScroller &&
                el.bounds.top <= band &&
                (toolbarBottom == null || el.bounds.top < toolbarBottom) &&
                geometryOk &&
                clean.isNotEmpty() &&
                clean !in HEADER_CHROME &&
                !HEADER_CLOCK.matches(el.label.orEmpty().trim())
        }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    }

    fun recipient(observation: Observation, pkg: String, recipientRef: String?): String? =
        recipientElement(observation, pkg, recipientRef)?.label

    /**
     * The ref that [recipient] resolved for [recipientRef], for a caller that must bind the approved send to the
     * exact node it read (the bench-chat and WeChat node-tree paths use this instead of a title string alone).
     */
    fun resolvedRecipientRef(observation: Observation, pkg: String, recipientRef: String?): String? =
        recipientElement(observation, pkg, recipientRef)?.ref

    private fun recipientElement(observation: Observation, pkg: String, recipientRef: String?): Element? {
        if (recipientRef.isNullOrBlank()) return null
        val front = foregroundWindow(observation)
        if (front != null && front.pkg != pkg) return null
        val exact = observation.elements.filter {
            it.pkg == pkg &&
                (front == null || front.windowId <= 0 || front.windowId == it.windowId) &&
                it.ref == recipientRef &&
                it.visible &&
                it.role == ElementRole.TEXT &&
                !it.sensitive &&
                !it.label.isNullOrBlank()
        }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        if ((recipientRef == "ocr:title" || recipientRef == "$pkg:id/title") &&
            pkg != "dev.pocketagent.m0target" &&
            !pkg.startsWith("dev.pocketagent.appui")
        ) {
            return topBandTitleCandidates(observation, pkg).singleOrNull()
        }
        return null
    }

    fun body(observation: Observation, pkg: String): String? =
        inputElement(observation, pkg)?.value

    fun inputElement(observation: Observation, pkg: String): Element? {
        val front = foregroundWindow(observation)
        if (front != null && front.pkg != pkg) return null
        fun usable(it: Element) = it.pkg == pkg && (front == null || front.windowId <= 0 || front.windowId == it.windowId) &&
            it.visible && !it.searchField && !it.sensitive && !it.sensitiveField
        observation.ocrInput?.takeIf(::usable)?.let { return it }
        val editors = observation.elements.filter {
            it.role == ElementRole.EDIT_TEXT && usable(it)
        }
        if (SmsObservationEvidence.isSms(observation) ||
            observation.elements.any { it.pkg == pkg && it.ref == SmsObservationEvidence.RECIPIENT_REF }) {
            val composers = editors.filter(SmsObservationEvidence::isComposerElement)
            if (composers.isNotEmpty()) return composers.singleOrNull()
            return editors.singleOrNull { !SmsObservationEvidence.isRecipientElement(it) }
        }
        val known = editors.filter { it.ref == "$pkg:id/input" }
        if (known.isNotEmpty()) return known.singleOrNull()
        val lowest = editors.maxOfOrNull { it.bounds.bottom } ?: return null
        return editors.singleOrNull { it.bounds.bottom == lowest }
    }

    fun effect(observation: Observation, pkg: String, recipientRef: String?): EffectDigest? {
        val recipient = recipient(observation, pkg, recipientRef) ?: return null
        val body = body(observation, pkg) ?: return null
        return EffectDigests.compute(recipient, body)
    }

    /**
     * CAP-2: the effect of **this action**, with one fallback the configured recipient/body pair cannot cover.
     *
     * An IME submit (Enter/Next) on a *recipient* field — Messages' "New conversation" — has no conversation title
     * yet and no message body, so [effect] is null and the gate handed off `effect_unobservable` before the owner
     * could even be asked (msg01 20261129-095514, 3/3 runs). What the owner is confirming there is the field's
     * own words: the recipient that will get the conversation. The digest is (field text, empty body); the empty
     * body is what tells [SubmitEffect] this is a non-send submit and [EffectVerifier] not to look for a bubble.
     *
     * The configured recipient/body pair always wins: a real conversation screen keeps the send-shaped digest even
     * when a text field also exists.
     */
    fun effectFor(request: ActionRequest, observation: Observation, recipientRef: String?): EffectDigest? {
        effect(observation, request.target.pkg, recipientRef)?.let { return it }
        if (request.params !is ActionParams.EditorAction) return null
        val target = observedTarget(request, observation) ?: return null
        if (target.role != ElementRole.EDIT_TEXT) return null
        val text = target.value?.trim().orEmpty()
        if (text.isEmpty()) return null
        return EffectDigests.compute(recipient = text, body = "")
    }

    /** Number of visible text bubbles carrying [body] in the target conversation. */
    fun bubbleCount(observation: Observation, pkg: String, body: String): Int =
        observation.elements.count {
            it.pkg == pkg &&
                it.role == ElementRole.TEXT &&
                it.visible &&
                !it.sensitive &&
                it.label == body
        }

    fun observedTarget(request: dev.pocketagent.contracts.ActionRequest, observation: Observation): Element? {
        return when (val params = request.params) {
            // A point write names the OCR row it will replace; the row itself is the observed target.
            is dev.pocketagent.contracts.ActionParams.SetTextAt -> observation.observedElement(request.target)
            // A hold resolves the element under it the same way a tap does: it is a coordinate gesture at the
            // element's centre, so the element it acted on is the element at that point.
            dev.pocketagent.contracts.ActionParams.Tap,
            dev.pocketagent.contracts.ActionParams.LongPress,
            dev.pocketagent.contracts.ActionParams.DoubleTap,
            -> elementsMatching(request, observation)
            is dev.pocketagent.contracts.ActionParams.TapAt -> {
                // C4: match SensitivityRules.classifyPointTap — filter by displayId and target pkg,
                // prefer actionable controls, and break ties by smallest bounding area.
                val hits = observation.elements.filter {
                    it.displayId == request.target.displayId &&
                        (request.target.pkg.isBlank() || it.pkg == request.target.pkg) &&
                        it.visible &&
                        params.x >= it.bounds.left && params.x < it.bounds.right &&
                        params.y >= it.bounds.top && params.y < it.bounds.bottom
                }
                hits.filter { it.actionable }.ifEmpty { hits }.minByOrNull {
                    (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top)
                }
            }

            // A swipe names no ref; what it touches is the control under the finger when it lands. The same choice
            // [SensitivityRules] judges it by (the smallest control there), so an approval is bound to exactly what
            // was classified, and only within the app and display the request names.
            is dev.pocketagent.contracts.ActionParams.Swipe -> {
                val hits = observation.elements.filter {
                    it.displayId == request.target.displayId &&
                        it.pkg == request.target.pkg &&
                        it.visible &&
                        params.fromX >= it.bounds.left && params.fromX < it.bounds.right &&
                        params.fromY >= it.bounds.top && params.fromY < it.bounds.bottom
                }
                hits.filter { it.actionable }.ifEmpty { hits }.minByOrNull {
                    (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top)
                }
            }

            else -> elementsMatching(request, observation)
        }
    }

    /**
     * Whether an action acts on the app in front rather than on one of its elements, so there is none to find.
     *
     * Demanding one refused every back and every key press the model made (`target_unobservable`, measured on 5560).
     * What still holds for these: the display, the epoch, own UI, and that the app named is the one in front. A key
     * that submits is not one of these: it carries whatever is focused, and nothing here can say what that is.
     */
    fun actsOnTheWindow(params: dev.pocketagent.contracts.ActionParams): Boolean = when (params) {
        is dev.pocketagent.contracts.ActionParams.System,
        dev.pocketagent.contracts.ActionParams.Back,
        -> true
        is dev.pocketagent.contracts.ActionParams.Key ->
            dev.pocketagent.contracts.KeySpec.of(params.keyCode)?.submits == false
        else -> false
    }

    private fun elementsMatching(
        request: dev.pocketagent.contracts.ActionRequest,
        observation: Observation,
    ): Element? = observation.elements.firstOrNull {
        // S3: `ref` is unique only within a display, so it must match the one the request names.
        it.displayId == request.target.displayId &&
            it.visible &&
            it.ref == request.target.ref &&
            it.pkg == request.target.pkg &&
            (request.target.windowId <= 0 || it.windowId == request.target.windowId)
    }
}
