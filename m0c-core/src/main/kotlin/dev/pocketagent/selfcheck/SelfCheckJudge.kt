/*
 * Every self-check verdict, as a pure function of facts.
 *
 * This is the part of the self-check that is worth testing: the port can only observe or act, and a broken phone is
 * represented by the same data a fake produces. The rules are Mika's where they exist (device floor, accessibility
 * states, notification/battery partials, own focus, Settings on main, blank frames, keyboard-aware back), plus this
 * build's own additions (no adb port, long-press effect, planner identity and one reachability call).
 */
package dev.pocketagent.selfcheck

/** What a judgement says, before the runner attaches the item and its duration. */
data class JudgeOutcome(
    val status: CheckStatus,
    val detail: String,
    val fix: Fix? = null,
) {
    companion object {
        fun pass(detail: String) = JudgeOutcome(CheckStatus.Passed, detail)
        fun partial(detail: String, fix: Fix) = JudgeOutcome(CheckStatus.Partial, detail, fix)
        fun fail(detail: String, fix: Fix) = JudgeOutcome(CheckStatus.Failed, detail, fix)
        fun skip(detail: String, fix: Fix? = null) = JudgeOutcome(CheckStatus.Skipped, detail, fix)
    }
}

object SelfCheckJudge {

    private const val STALL_MS = 3_000L
    private const val SLOW_SHELL_MS = 1_000L

    /** Device facts + Mika's floor: Android 12+, a path to phone control, wireless debugging when available. */
    fun device(f: DeviceFacts): JudgeOutcome {
        val abi = f.abis.firstOrNull() ?: "unknown ABI"
        val wireless = when (f.wirelessDebugging) {
            true -> "present"
            false -> "missing"
            null -> "unknown"
        }
        val detail = "${f.modelName.ifBlank { "unknown model" }}, Android ${f.androidRelease.ifBlank { "?" }} " +
            "(SDK ${f.sdk}), $abi, wireless debugging $wireless"
        if (f.sdk < DeviceFacts.MIN_PHONE_SDK) return JudgeOutcome.fail(detail, Fix.PhoneTooOld)
        if (f.developerOptionsPage == false && f.wirelessDebugging == false) {
            return JudgeOutcome.fail("$detail; developer options and wireless debugging are both missing", Fix.NoDeveloperOptions)
        }
        if (f.wirelessDebugging == false) return JudgeOutcome.partial(detail, Fix.NoWirelessDebugging)
        if (f.wirelessDebugging == null) {
            return JudgeOutcome.partial("$detail; wireless debugging state could not be read", Fix.NoWirelessDebugging)
        }
        return JudgeOutcome.pass(detail)
    }

    /**
     * The two accessibility states are two failures; notifications and battery are limitations, not blockers.
     * The first blocking state wins, and its fix is the one the owner should take first.
     */
    fun permissions(f: PermissionFacts): JudgeOutcome {
        val accessibility = when (f.accessibility) {
            AccessibilityBinding.Off -> "off"
            AccessibilityBinding.EnabledNotBound -> "enabled, not bound"
            AccessibilityBinding.Bound -> "on (bound)"
        }
        val battery = when (f.batteryUnrestricted) {
            true -> "unrestricted"
            false -> "restricted"
            null -> "unreadable"
        }
        val detail = "accessibility $accessibility, notifications " +
            (if (f.notificationsAllowed) "allowed" else "blocked") + ", battery $battery"
        return when {
            f.accessibility == AccessibilityBinding.Off -> JudgeOutcome.fail(detail, Fix.TurnOnAccessibility)
            f.accessibility == AccessibilityBinding.EnabledNotBound ->
                JudgeOutcome.fail(detail, Fix.RestartAccessibility)
            !f.notificationsAllowed -> JudgeOutcome.partial(detail, Fix.AllowNotifications)
            f.batteryUnrestricted == false -> JudgeOutcome.partial(detail, Fix.AllowBattery)
            else -> JudgeOutcome.pass(detail)
        }
    }

    /** `no_adb_port` is named as itself; a reachable shell reports uid, how it started, and the median call. */
    fun helper(f: HelperFacts): JudgeOutcome {
        if (!f.reachable) {
            val why = when {
                f.noAdbPort -> "no_adb_port: paired, but no adbd port was found"
                !f.problem.isNullOrBlank() -> f.problem
                else -> "the helper shell did not answer within 10 s"
            }
            val fix = when {
                f.noAdbPort -> Fix.CheckWirelessDebugging
                f.problem?.contains("pair", ignoreCase = true) == true -> Fix.CheckPairing
                else -> Fix.SetUpPhoneControl
            }
            return JudgeOutcome.fail(why, fix)
        }
        val who = when (val uid = f.uid) {
            0 -> "root"
            2000 -> "shell"
            null -> "unknown uid"
            else -> "uid $uid"
        }
        val how = f.startedVia ?: "unknown start path"
        val median = f.medianRoundTripMs?.let { "$it ms" } ?: "unknown"
        val detail = "running as $who, $how, median round trip $median"
        val partial = when {
            f.uid != null && f.uid != 0 && f.uid != 2000 -> Fix.SetUpPhoneControl
            f.medianRoundTripMs != null && f.medianRoundTripMs > SLOW_SHELL_MS -> Fix.SetUpPhoneControl
            else -> null
        }
        return if (partial == null) JudgeOutcome.pass(detail) else JudgeOutcome.partial(detail, partial)
    }

    /**
     * The display exists, and on Android 14+ it has its own focus. A missing own-focus/trusted flag is a partial:
     * the display may work, but input focus can leak to the owner's screen.
     */
    fun display(f: DisplayFacts): JudgeOutcome {
        if (!f.created) return JudgeOutcome.fail(f.problem ?: "the virtual display could not be created", Fix.DisplayFailed)
        val own = when (f.ownFocus) { true -> "yes"; false -> "no"; null -> "unknown" }
        val trusted = when (f.trusted) { true -> "yes"; false -> "no"; null -> "unknown" }
        val detail = "created ${f.width}x${f.height}, own focus $own, trusted $trusted"
        return when {
            f.sdk < DeviceFacts.OWN_FOCUS_SDK ->
                JudgeOutcome.partial("$detail (own focus needs Android 14)", Fix.FocusShared)
            f.ownFocus != true -> JudgeOutcome.partial(detail, Fix.FocusShared)
            f.trusted != true -> JudgeOutcome.partial(detail, Fix.FocusShared)
            else -> JudgeOutcome.pass(detail)
        }
    }

    /**
     * The target must be on our display, Settings must be on our display too, and Settings on the owner's screen is
     * the one failure that says the check itself touched the wrong screen.
     */
    fun appLaunch(f: AppLaunchFacts): JudgeOutcome {
        if (f.problem != null) return JudgeOutcome.fail(f.problem, Fix.LaunchFailed)
        if (!f.targetOnDisplay) {
            return JudgeOutcome.fail(
                if (f.targetOnMain) "our target opened on the main screen" else "our target did not reach the display",
                Fix.LaunchFailed,
            )
        }
        if (!f.targetReopened) {
            return JudgeOutcome.fail("the target did not reopen after Settings", Fix.LaunchFailed)
        }
        return when (f.settings) {
            SettingsPlace.OpenedOnDisplay -> JudgeOutcome.pass("target and Settings both opened on the virtual display")
            SettingsPlace.OpenedOnMain -> JudgeOutcome.fail(
                "target ok; Settings opened on the main screen",
                Fix.SettingsOnMain,
            )
            SettingsPlace.InUseOnMain -> JudgeOutcome.partial(
                "target ok; Settings is in use on the main screen, so it was not opened",
                Fix.SettingsInUse,
            )
            SettingsPlace.NoSettings -> JudgeOutcome.partial(
                "target ok; no system Settings app was found",
                Fix.LaunchFailed,
            )
            SettingsPlace.NotLaunched -> JudgeOutcome.partial(
                "target ok; Settings did not open",
                Fix.LaunchFailed,
            )
            SettingsPlace.Unconfirmed -> JudgeOutcome.partial(
                "target ok; Settings launch could not be confirmed on this display",
                Fix.LaunchFailed,
            )
        }
    }

    /**
     * A missing control is a tree failure. A black or blank frame is its own failure; a frame without our marker is
     * the mirrored-frame case — the display is showing pixels from somewhere else.
     */
    fun screenReading(f: ScreenReadingFacts): JudgeOutcome {
        if (f.problem != null) return JudgeOutcome.fail(f.problem, Fix.ReadFailed)
        if (f.elementCount <= 0) return JudgeOutcome.fail("the target's screen is empty", Fix.ReadFailed)
        if (f.missing.isNotEmpty()) {
            return JudgeOutcome.fail("controls missing from the tree: ${f.missing.joinToString(", ")}", Fix.ReadFailed)
        }
        if (!f.framePresent) {
            return JudgeOutcome.fail("tree ok; no screenshot came back from the display", Fix.BlankFrames)
        }
        if (f.frameBlack) {
            return JudgeOutcome.fail("tree ok; the screenshot is black", Fix.BlankFrames)
        }
        if (f.frameBlank) {
            return JudgeOutcome.fail("tree ok; the screenshot is blank", Fix.BlankFrames)
        }
        if (!f.frameHasMarker) {
            return JudgeOutcome.fail(
                "tree ok; the ${f.frameWidth}x${f.frameHeight} frame is not this page (mirrored or wrong display)",
                Fix.WrongFrame,
            )
        }
        return JudgeOutcome.pass(
            "${f.elementCount} elements, all expected found; ${f.frameWidth}x${f.frameHeight} frame not blank and marked",
        )
    }

    /**
     * Every action is judged by its effect, not by the gate's acceptance. A long press that changed nothing is a
     * failure; the same is true of Back. Only a Chinese-typing failure is a partial, matching Mika.
     */
    fun actions(f: ActionFacts): JudgeOutcome {
        if (f.problem != null) return JudgeOutcome.fail(f.problem, Fix.ActionFailed)
        val bad = buildList {
            if (!f.tapOk) add("tap")
            if (!f.longPressOk) add("long press")
            if (!f.typeLatinOk) add("type ASCII")
            if (!f.typeCjkOk) add("type Chinese")
            if (!f.scrollOk) add("scroll")
            if (!f.backOk) add("back")
        }
        val keyboard = if (f.keyboardPressesIgnored > 0) {
            ", ${f.keyboardPressesIgnored} keyboard press(es) ignored"
        } else ""
        val detail = if (bad.isEmpty()) {
            "tap, long press, type ASCII, type Chinese, scroll and back all showed their effect" +
                " (${f.backPresses} back press(es)$keyboard)"
        } else {
            bad.joinToString(", ") { "$it failed" } + " (${detailSuffix(f)})"
        }
        return when {
            bad.isEmpty() -> JudgeOutcome.pass(detail)
            bad == listOf("type Chinese") -> JudgeOutcome.partial(detail, Fix.ActionFailed)
            else -> JudgeOutcome.fail(detail, Fix.ActionFailed)
        }
    }

    private fun detailSuffix(f: ActionFacts): String {
        val parts = mutableListOf<String>()
        if (f.tapOk) parts += "tap ok"
        if (f.longPressOk) parts += "long press ok"
        if (f.typeLatinOk) parts += "type ASCII ok"
        if (f.typeCjkOk) parts += "type Chinese ok"
        if (f.scrollOk) parts += "scroll ok"
        if (f.backOk) parts += "back ok"
        return if (parts.isEmpty()) "nothing showed an effect" else parts.joinToString(", ")
    }

    /** Frames or tree stopped for over three seconds: the vivo "picture freezes" defect. */
    fun staysAlive(f: StaysAliveFacts): JudgeOutcome {
        if (f.problem != null) return JudgeOutcome.fail(f.problem, Fix.FramesStopped)
        val frameStall = f.frameStallMs
        if (f.framesSeen == 0 || frameStall == null) {
            return JudgeOutcome.fail("no distinct frames arrived", Fix.BlankFrames)
        }
        if (frameStall > STALL_MS) {
            return JudgeOutcome.fail("frames stopped for ${frameStall / 1000}s", Fix.FramesStopped)
        }
        val treeStall = f.treeStallMs
        if (f.treeSeen == 0 || treeStall == null) {
            return JudgeOutcome.fail("the tree never changed during the alive window", Fix.FramesStopped)
        }
        if (treeStall > STALL_MS) {
            return JudgeOutcome.fail("the tree stopped for ${treeStall / 1000}s", Fix.FramesStopped)
        }
        return JudgeOutcome.pass(
            "frames changed ${f.framesSeen} times, tree changed ${f.treeSeen} times over ${f.durationMs / 1000}s " +
                "(worst frame gap ${frameStall} ms, worst tree gap ${treeStall} ms)",
        )
    }

    /**
     * The planner the task loop will actually use, named, with one minimal call.
     *
     * A model that is not the configured eco model is a **partial**, not hidden: tasks still run, but they run on a
     * different model than the one the build was set up with. Reachability is the hard part; a failed tiny call fails
     * this item.
     */
    fun model(f: ModelFacts): JudgeOutcome {
        if (!f.probeAvailable) {
            return JudgeOutcome.skip("the planner probe is not wired in this build", Fix.SkippedByDesign)
        }
        if (!f.configured) {
            return JudgeOutcome.fail(f.problem ?: "no planner model is configured", Fix.ModelNotConfigured)
        }
        val provider = f.provider.orEmpty().ifBlank { "?" }
        val model = f.model.orEmpty().ifBlank { "?" }
        val host = f.baseHost.orEmpty().ifBlank { "?" }
        val where = "provider=$provider, model=$model, endpoint host=$host"
        val r = f.reachability
        if (r == null || !r.ok) {
            val why = when {
                r == null -> "no reachability result"
                r.httpStatus != null -> "HTTP ${r.httpStatus}, ${r.latencyMs} ms" +
                    (r.failure?.let { " ($it)" } ?: "")
                else -> "no HTTP status, ${r.latencyMs} ms" + (r.failure?.let { " ($it)" } ?: "")
            }
            return JudgeOutcome.fail("$where; $why", Fix.ModelUnreachable)
        }
        val ok = "HTTP ${r.httpStatus ?: "2xx"} in ${r.latencyMs} ms"
        val expected = f.expectedModel
        return if (!expected.isNullOrBlank() && !model.equals(expected, ignoreCase = true)) {
            JudgeOutcome.partial(
                "$where; $ok — planner is not the configured eco model $expected",
                Fix.ModelNotEco,
            )
        } else {
            JudgeOutcome.pass("$where; $ok")
        }
    }

    /** The owner's screen must not change at all; the check itself is the only thing that could change it. */
    fun mainScreen(before: String?, after: String?): JudgeOutcome = when {
        before == null || after == null -> JudgeOutcome.skip("the owner's screen could not be read")
        before == after -> JudgeOutcome.pass("owner's top task unchanged ($after)")
        else -> JudgeOutcome.fail("owner's screen changed from $before to $after", Fix.MainScreenChanged)
    }
}
