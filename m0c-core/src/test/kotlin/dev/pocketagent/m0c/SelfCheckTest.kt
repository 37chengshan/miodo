package dev.pocketagent.m0c

import dev.pocketagent.selfcheck.AccessibilityBinding
import dev.pocketagent.selfcheck.ActionFacts
import dev.pocketagent.selfcheck.AppLaunchFacts
import dev.pocketagent.selfcheck.CheckStatus
import dev.pocketagent.selfcheck.DeviceFacts
import dev.pocketagent.selfcheck.DisplayFacts
import dev.pocketagent.selfcheck.Fix
import dev.pocketagent.selfcheck.HelperFacts
import dev.pocketagent.selfcheck.ModelFacts
import dev.pocketagent.selfcheck.PermissionFacts
import dev.pocketagent.selfcheck.PlannerReachability
import dev.pocketagent.selfcheck.ScreenReadingFacts
import dev.pocketagent.selfcheck.SelfCheck
import dev.pocketagent.selfcheck.SelfCheckPort
import dev.pocketagent.selfcheck.SelfCheckReport
import dev.pocketagent.selfcheck.SelfCheckRunner
import dev.pocketagent.selfcheck.SelfCheckState
import dev.pocketagent.selfcheck.SettingsPlace
import dev.pocketagent.selfcheck.StaysAliveFacts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The self-check says what this phone can actually do.
 *
 * Every verdict is driven through the public [SelfCheckPort], so the same fake can break one fact at a time and the
 * test reads the result the owner would. No verdict below needs a phone, a display or a shell.
 */
class SelfCheckTest {

    /** A phone where everything works, unless a test breaks one thing. */
    private class FakePort(
        var device: DeviceFacts = healthyDevice(),
        var permissions: PermissionFacts = PermissionFacts(
            accessibility = AccessibilityBinding.Bound,
            notificationsAllowed = true,
            batteryUnrestricted = true,
        ),
        var helper: HelperFacts = HelperFacts(
            reachable = true,
            uid = 2000,
            startedVia = "paired wireless debugging",
            medianRoundTripMs = 8,
        ),
        var display: DisplayFacts = DisplayFacts(
            created = true,
            width = 1080,
            height = 2400,
            ownFocus = true,
            trusted = true,
            sdk = 34,
        ),
        var appLaunch: AppLaunchFacts = AppLaunchFacts(
            targetOnDisplay = true,
            settings = SettingsPlace.OpenedOnDisplay,
            targetReopened = true,
        ),
        var screen: ScreenReadingFacts = ScreenReadingFacts(
            elementCount = 12,
            missing = emptyList(),
            frameWidth = 1080,
            frameHeight = 2400,
            frameBlack = false,
            frameBlank = false,
            frameHasMarker = true,
        ),
        var actions: ActionFacts = ActionFacts(
            tapOk = true,
            longPressOk = true,
            typeLatinOk = true,
            typeCjkOk = true,
            scrollOk = true,
            backOk = true,
            backPresses = 2,
            keyboardPressesIgnored = 1,
        ),
        var alive: StaysAliveFacts = StaysAliveFacts(
            durationMs = 15_000,
            framesSeen = 20,
            frameStallMs = 700,
            treeSeen = 30,
            treeStallMs = 600,
        ),
        var model: ModelFacts = healthyModel(),
        var mainBefore: String? = "dev.pocketagent.appui.proto/.MainActivity",
        var mainAfter: String? = "dev.pocketagent.appui.proto/.MainActivity",
        var releaseFails: Throwable? = null,
    ) : SelfCheckPort {
        var released = 0
        val calls = mutableListOf<String>()

        override fun deviceFacts(): DeviceFacts { calls += "device"; return device }
        override fun permissionFacts(): PermissionFacts { calls += "permissions"; return permissions }
        override fun helperFacts(): HelperFacts { calls += "helper"; return helper }
        override fun displayFacts(): DisplayFacts { calls += "display"; return display }
        override fun appLaunchFacts(): AppLaunchFacts { calls += "appLaunch"; return appLaunch }
        override fun screenReadingFacts(): ScreenReadingFacts { calls += "screen"; return screen }
        override fun actionFacts(): ActionFacts { calls += "actions"; return actions }
        override fun staysAliveFacts(): StaysAliveFacts { calls += "alive"; return alive }
        override fun modelFacts(): ModelFacts { calls += "model"; return model }
        override fun mainScreenTop(): String? = if (calls.isEmpty()) mainBefore else mainAfter

        override fun release() {
            released++
            releaseFails?.let { throw it }
        }
    }

    private fun run(port: FakePort, budget: Long = SelfCheckRunner.TOTAL_BUDGET_MS): SelfCheckState =
        SelfCheckRunner(port = port, budgetMs = budget).run()

    private fun SelfCheckState.reason(check: SelfCheck): String = of(check).detail

    @Test
    fun aHealthyPhonePassesEveryActiveItemAndSkipsOnlyTheAbsentOnes() {
        val state = run(FakePort())
        assertEquals(SelfCheckState.Phase.Done, state.phase)
        assertEquals(10, state.passed, state.results.joinToString { "${it.check.key}=${it.status}" })
        assertEquals(0, state.failed)
        assertEquals(0, state.partial)
        assertEquals(3, state.skipped)
        assertEquals(
            listOf(SelfCheck.BROWSER, SelfCheck.SANDBOX, SelfCheck.APP_COPIES).map { it.ordinal }.toSet(),
            state.results.filter { it.status == CheckStatus.Skipped }.map { it.check.ordinal }.toSet(),
        )
        assertNotNull(state.facts, "device facts are published for the page")
    }

    @Test
    fun theDisplayIsAlwaysReleasedEvenWhenOneItemThrows() {
        val port = FakePort()
        run(port)
        assertEquals(1, port.released)
        // release is the runner's business; a port whose release throws must not fail the run.
        val failingRelease = FakePort(releaseFails = IllegalStateException("close failed"))
        run(failingRelease)
        assertEquals(1, failingRelease.released)
        // And an item that throws still reaches the one release.
        val delegate = FakePort()
        val throwing = object : SelfCheckPort by delegate {
            override fun deviceFacts(): DeviceFacts = throw IllegalStateException("boom")
        }
        SelfCheckRunner(throwing).run()
        assertEquals(1, delegate.released)
    }

    @Test
    fun aDependencyThatDidNotPassSkipsTheNextItemAndNamesTheBlocker() {
        // Reporting "tap failed" when the tap could not be tried sends the owner to debug the wrong thing.
        val port = FakePort(permissions = PermissionFacts(accessibility = AccessibilityBinding.Off))
        val state = run(port)
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.PERMISSIONS).status)
        assertTrue(state.of(SelfCheck.PERMISSIONS).detail.contains("off"))
        val launch = state.of(SelfCheck.APP_LAUNCH)
        assertEquals(CheckStatus.Skipped, launch.status)
        assertEquals(SelfCheck.PERMISSIONS, launch.blockedBy)
        assertTrue(launch.detail.contains("needs permissions"), launch.detail)
        // The checks that do not need permissions still ran.
        assertTrue(state.of(SelfCheck.DEVICE).passed)
        assertTrue(state.of(SelfCheck.MODEL).passed)
    }

    @Test
    fun aDeviceBelowAndroid12FailsAndMissingWirelessDebuggingIsAPartial() {
        val old = run(FakePort(device = healthyDevice(sdk = 30, release = "11")))
        assertEquals(CheckStatus.Failed, old.of(SelfCheck.DEVICE).status)
        assertEquals(Fix.PhoneTooOld, old.of(SelfCheck.DEVICE).fix)

        val wireless = run(FakePort(device = healthyDevice(wireless = false)))
        assertEquals(CheckStatus.Partial, wireless.of(SelfCheck.DEVICE).status)
        assertEquals(Fix.NoWirelessDebugging, wireless.of(SelfCheck.DEVICE).fix)
        assertTrue(wireless.of(SelfCheck.DEVICE).detail.contains("wireless debugging missing"))

        val noDevOptions = run(FakePort(device = healthyDevice(wireless = false, developerOptions = false)))
        assertEquals(CheckStatus.Failed, noDevOptions.of(SelfCheck.DEVICE).status)
        assertEquals(Fix.NoDeveloperOptions, noDevOptions.of(SelfCheck.DEVICE).fix)
    }

    @Test
    fun accessibilityOffAndEnabledButUnboundAreTwoDifferentFailures() {
        val off = run(FakePort(permissions = PermissionFacts(accessibility = AccessibilityBinding.Off)))
        assertEquals(CheckStatus.Failed, off.of(SelfCheck.PERMISSIONS).status)
        assertEquals(Fix.TurnOnAccessibility, off.of(SelfCheck.PERMISSIONS).fix)

        val paused = run(
            FakePort(
                permissions = PermissionFacts(
                    accessibility = AccessibilityBinding.EnabledNotBound,
                    notificationsAllowed = true,
                    batteryUnrestricted = true,
                ),
            ),
        )
        assertEquals(CheckStatus.Failed, paused.of(SelfCheck.PERMISSIONS).status)
        assertEquals(Fix.RestartAccessibility, paused.of(SelfCheck.PERMISSIONS).fix)
        assertTrue(paused.of(SelfCheck.PERMISSIONS).detail.contains("not bound"))
    }

    @Test
    fun blockedNotificationsAndRestrictedBatteryArePartialsWithTheirOwnFixes() {
        val notifications = run(
            FakePort(
                permissions = PermissionFacts(
                    accessibility = AccessibilityBinding.Bound,
                    notificationsAllowed = false,
                    batteryUnrestricted = true,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, notifications.of(SelfCheck.PERMISSIONS).status)
        assertEquals(Fix.AllowNotifications, notifications.of(SelfCheck.PERMISSIONS).fix)

        val battery = run(
            FakePort(
                permissions = PermissionFacts(
                    accessibility = AccessibilityBinding.Bound,
                    notificationsAllowed = true,
                    batteryUnrestricted = false,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, battery.of(SelfCheck.PERMISSIONS).status)
        assertEquals(Fix.AllowBattery, battery.of(SelfCheck.PERMISSIONS).fix)
        // A partial permission passes the dependency rule: the display may still be opened.
        assertTrue(battery.of(SelfCheck.VIRTUAL_DISPLAY).status != CheckStatus.Skipped)
    }

    @Test
    fun helperNoAdbPortIsNamedAsItself() {
        val state = run(
            FakePort(
                helper = HelperFacts(
                    reachable = false,
                    noAdbPort = true,
                    problem = "paired, but no adbd port was found",
                ),
            ),
        )
        val r = state.of(SelfCheck.HELPER)
        assertEquals(CheckStatus.Failed, r.status)
        assertTrue(r.detail.contains("no_adb_port"), r.detail)
        assertEquals(Fix.CheckWirelessDebugging, r.fix)
        assertEquals(SelfCheck.HELPER, state.of(SelfCheck.VIRTUAL_DISPLAY).blockedBy)
    }

    @Test
    fun aReachableHelperReportsUidStartPathAndMedianRoundTrip() {
        val state = run(FakePort())
        val r = state.of(SelfCheck.HELPER)
        assertEquals(CheckStatus.Passed, r.status)
        assertTrue(r.detail.contains("running as shell"))
        assertTrue(r.detail.contains("paired wireless debugging"))
        assertTrue(r.detail.contains("median round trip 8 ms"))
    }

    @Test
    fun aSlowShellIsAPartialAndAnUnknownUidIsAPartial() {
        val slow = run(
            FakePort(
                helper = HelperFacts(
                    reachable = true,
                    uid = 2000,
                    startedVia = "paired wireless debugging",
                    medianRoundTripMs = 2_500,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, slow.of(SelfCheck.HELPER).status)
        assertEquals(Fix.SetUpPhoneControl, slow.of(SelfCheck.HELPER).fix)

        val oddUid = run(
            FakePort(
                helper = HelperFacts(
                    reachable = true,
                    uid = 10_123,
                    startedVia = "unknown start path",
                    medianRoundTripMs = 5,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, oddUid.of(SelfCheck.HELPER).status)
        assertTrue(oddUid.of(SelfCheck.HELPER).detail.contains("uid 10123"))
    }

    @Test
    fun virtualDisplayFocusIsAPartialWhenTheFlagIsMissingOrThePhoneIsOlder() {
        val old = run(FakePort(display = DisplayFacts(created = true, width = 1, height = 1, sdk = 33)))
        assertEquals(CheckStatus.Partial, old.of(SelfCheck.VIRTUAL_DISPLAY).status)
        assertEquals(Fix.FocusShared, old.of(SelfCheck.VIRTUAL_DISPLAY).fix)

        val noFocus = run(
            FakePort(
                display = DisplayFacts(
                    created = true,
                    width = 1080,
                    height = 2400,
                    ownFocus = false,
                    trusted = true,
                    sdk = 34,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, noFocus.of(SelfCheck.VIRTUAL_DISPLAY).status)
        assertTrue(noFocus.of(SelfCheck.VIRTUAL_DISPLAY).detail.contains("own focus no"))

        val noTrust = run(
            FakePort(
                display = DisplayFacts(
                    created = true,
                    width = 1080,
                    height = 2400,
                    ownFocus = true,
                    trusted = null,
                    sdk = 34,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, noTrust.of(SelfCheck.VIRTUAL_DISPLAY).status)
        assertTrue(noTrust.of(SelfCheck.VIRTUAL_DISPLAY).detail.contains("trusted unknown"))
    }

    @Test
    fun settingsOnTheMainScreenIsTheFailureThatMattersMost() {
        val state = run(
            FakePort(
                appLaunch = AppLaunchFacts(
                    targetOnDisplay = true,
                    settings = SettingsPlace.OpenedOnMain,
                    targetReopened = true,
                ),
            ),
        )
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.APP_LAUNCH).status)
        assertEquals(Fix.SettingsOnMain, state.of(SelfCheck.APP_LAUNCH).fix)
        assertTrue(state.of(SelfCheck.APP_LAUNCH).detail.contains("Settings opened on the main screen"))
        assertEquals(CheckStatus.Skipped, state.of(SelfCheck.SCREEN_READING).status)
        assertEquals(SelfCheck.APP_LAUNCH, state.of(SelfCheck.SCREEN_READING).blockedBy)
    }

    @Test
    fun settingsInUseNoSettingsAndTargetNotOpeningAreDistinctOutcomes() {
        val inUse = run(
            FakePort(
                appLaunch = AppLaunchFacts(
                    targetOnDisplay = true,
                    settings = SettingsPlace.InUseOnMain,
                    targetReopened = true,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, inUse.of(SelfCheck.APP_LAUNCH).status)
        assertEquals(Fix.SettingsInUse, inUse.of(SelfCheck.APP_LAUNCH).fix)

        val noSettings = run(
            FakePort(
                appLaunch = AppLaunchFacts(
                    targetOnDisplay = true,
                    settings = SettingsPlace.NoSettings,
                    targetReopened = true,
                ),
            ),
        )
        assertEquals(CheckStatus.Partial, noSettings.of(SelfCheck.APP_LAUNCH).status)

        val notOpened = run(FakePort(appLaunch = AppLaunchFacts(targetOnDisplay = false)))
        assertEquals(CheckStatus.Failed, notOpened.of(SelfCheck.APP_LAUNCH).status)
        assertEquals(Fix.LaunchFailed, notOpened.of(SelfCheck.APP_LAUNCH).fix)
        assertEquals(SelfCheck.APP_LAUNCH, notOpened.of(SelfCheck.SCREEN_READING).blockedBy)
    }

    @Test
    fun aMissingControlOrABlackOrBlankFrameIsAFailure() {
        val missing = run(
            FakePort(screen = ScreenReadingFacts(elementCount = 5, missing = listOf("自检按钮"), frameHasMarker = true)),
        )
        assertEquals(CheckStatus.Failed, missing.of(SelfCheck.SCREEN_READING).status)
        assertEquals(Fix.ReadFailed, missing.of(SelfCheck.SCREEN_READING).fix)
        assertTrue(missing.of(SelfCheck.SCREEN_READING).detail.contains("自检按钮"))

        val black = run(FakePort(screen = ScreenReadingFacts(elementCount = 5, frameBlack = true, frameHasMarker = false)))
        assertEquals(CheckStatus.Failed, black.of(SelfCheck.SCREEN_READING).status)
        assertEquals(Fix.BlankFrames, black.of(SelfCheck.SCREEN_READING).fix)

        val blank = run(FakePort(screen = ScreenReadingFacts(elementCount = 5, frameBlank = true, frameHasMarker = false)))
        assertEquals(CheckStatus.Failed, blank.of(SelfCheck.SCREEN_READING).status)
        assertEquals(Fix.BlankFrames, blank.of(SelfCheck.SCREEN_READING).fix)

        val noFrame = run(FakePort(screen = ScreenReadingFacts(elementCount = 5, framePresent = false)))
        assertEquals(CheckStatus.Failed, noFrame.of(SelfCheck.SCREEN_READING).status)
        assertEquals(Fix.BlankFrames, noFrame.of(SelfCheck.SCREEN_READING).fix)
    }

    @Test
    fun aFrameWithoutTheTargetsMarkerIsTheMirroredFrameFailure() {
        val mirrored = run(
            FakePort(
                screen = ScreenReadingFacts(
                    elementCount = 12,
                    frameWidth = 1080,
                    frameHeight = 2400,
                    frameHasMarker = false,
                ),
            ),
        )
        assertEquals(CheckStatus.Failed, mirrored.of(SelfCheck.SCREEN_READING).status)
        assertEquals(Fix.WrongFrame, mirrored.of(SelfCheck.SCREEN_READING).fix)
        assertTrue(mirrored.of(SelfCheck.SCREEN_READING).detail.contains("mirrored"))
    }

    @Test
    fun longPressAndBackMustShowAnEffectAndOnlyChineseTypingIsAPartial() {
        val blindLongPress = run(FakePort(actions = healthyActions(longPressOk = false)))
        assertEquals(CheckStatus.Failed, blindLongPress.of(SelfCheck.ACTIONS).status)
        assertEquals(Fix.ActionFailed, blindLongPress.of(SelfCheck.ACTIONS).fix)
        assertTrue(blindLongPress.of(SelfCheck.ACTIONS).detail.contains("long press failed"))

        val blindBack = run(FakePort(actions = healthyActions(backOk = false)))
        assertEquals(CheckStatus.Failed, blindBack.of(SelfCheck.ACTIONS).status)
        assertTrue(blindBack.of(SelfCheck.ACTIONS).detail.contains("back failed"))

        val cjkOnly = run(FakePort(actions = healthyActions(typeCjkOk = false)))
        assertEquals(CheckStatus.Partial, cjkOnly.of(SelfCheck.ACTIONS).status)
        assertTrue(cjkOnly.of(SelfCheck.ACTIONS).detail.contains("type Chinese failed"))
    }

    @Test
    fun framesOrTreeStallingForThreeSecondsFailsTheAliveCheck() {
        val frames = run(FakePort(alive = healthyAlive(frameStallMs = 3_200)))
        assertEquals(CheckStatus.Failed, frames.of(SelfCheck.STAYS_ALIVE).status)
        assertEquals(Fix.FramesStopped, frames.of(SelfCheck.STAYS_ALIVE).fix)

        val tree = run(FakePort(alive = healthyAlive(treeStallMs = 3_200)))
        assertEquals(CheckStatus.Failed, tree.of(SelfCheck.STAYS_ALIVE).status)

        val noFrames = run(FakePort(alive = healthyAlive(framesSeen = 0, frameStallMs = null)))
        assertEquals(CheckStatus.Failed, noFrames.of(SelfCheck.STAYS_ALIVE).status)
        assertEquals(Fix.BlankFrames, noFrames.of(SelfCheck.STAYS_ALIVE).fix)
    }

    @Test
    fun plannerNotConfiguredUnreachableOrNotTheEcoModelAreAllSaidClearly() {
        val missing = run(FakePort(model = ModelFacts(configured = false)))
        assertEquals(CheckStatus.Failed, missing.of(SelfCheck.MODEL).status)
        assertEquals(Fix.ModelNotConfigured, missing.of(SelfCheck.MODEL).fix)

        val unreachable = run(
            FakePort(
                model = healthyModel().copy(
                    reachability = PlannerReachability(ok = false, httpStatus = 503, latencyMs = 220, failure = "upstream"),
                ),
            ),
        )
        val unreachableRow = unreachable.of(SelfCheck.MODEL)
        assertEquals(CheckStatus.Failed, unreachableRow.status)
        assertTrue(unreachableRow.detail.contains("HTTP 503"), unreachableRow.detail)
        assertEquals(Fix.ModelUnreachable, unreachableRow.fix)

        val wrongModel = run(FakePort(model = healthyModel().copy(model = "deepseek-chat")))
        val wrongRow = wrongModel.of(SelfCheck.MODEL)
        assertEquals(CheckStatus.Partial, wrongRow.status)
        assertEquals(Fix.ModelNotEco, wrongRow.fix)
        assertTrue(wrongRow.detail.contains("not the configured eco model deepseek-v4.1-flash-eco"), wrongRow.detail)
        assertTrue(wrongRow.detail.contains("endpoint host=api.deepseek.com"))
        assertFalse(wrongRow.detail.contains("sk-"), "a report must never carry a key")
    }

    @Test
    fun anUnwiredPlannerProbeIsSkippedRatherThanPassed() {
        val state = run(FakePort(model = ModelFacts(probeAvailable = false)))
        assertEquals(CheckStatus.Skipped, state.of(SelfCheck.MODEL).status)
        assertTrue(state.of(SelfCheck.MODEL).detail.contains("not wired"))
    }

    @Test
    fun aChangedOwnerScreenIsTheMostSeriousFailureAndAnUnreadableOneIsASkip() {
        val changed = run(FakePort(mainAfter = "com.android.settings/.Settings"))
        assertEquals(CheckStatus.Failed, changed.of(SelfCheck.MAIN_SCREEN).status)
        assertEquals(Fix.MainScreenChanged, changed.of(SelfCheck.MAIN_SCREEN).fix)

        val unreadable = run(FakePort(mainBefore = null, mainAfter = null))
        assertEquals(CheckStatus.Skipped, unreadable.of(SelfCheck.MAIN_SCREEN).status)
    }

    @Test
    fun anItemThatHangsTimesOutAndTheNextOneStillRuns() {
        val port = object : SelfCheckPort by FakePort() {
            override fun permissionFacts(): PermissionFacts {
                Thread.sleep(30_000)
                error("unreachable")
            }
        }
        val state = SelfCheckRunner(port).run()
        val r = state.of(SelfCheck.PERMISSIONS)
        assertEquals(CheckStatus.Failed, r.status)
        assertTrue(r.detail.contains("timed out"), r.detail)
        assertEquals(Fix.TimedOut, r.fix)
        assertTrue(state.of(SelfCheck.HELPER).passed, "the run must continue past a hang")
    }

    @Test
    fun aThrownCheckBecomesAFailureWithNoStack() {
        val port = object : SelfCheckPort by FakePort() {
            override fun deviceFacts(): DeviceFacts = throw IllegalStateException("boom")
        }
        val state = SelfCheckRunner(port).run()
        // The fake's deviceFacts throws before returning: no fact and no stack in the report.
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.DEVICE).status)
        assertTrue(state.of(SelfCheck.DEVICE).detail.startsWith("IllegalStateException"), state.of(SelfCheck.DEVICE).detail)
        assertFalse(state.of(SelfCheck.DEVICE).detail.contains("\n"))
    }

    @Test
    fun aSecondRunOnTheSameInstanceDoesNotRunAgain() {
        val port = FakePort()
        val runner = SelfCheckRunner(port)
        val first = runner.run()
        val second = runner.run()
        assertSame(first, second)
        assertEquals(1, port.released, "the port must not be driven twice")
    }

    @Test
    fun theBudgetIsNinetySecondsAndAnExpiredBudgetSkipsTheRest() {
        assertEquals(90_000L, SelfCheckRunner.TOTAL_BUDGET_MS)
        val state = run(FakePort(), budget = 0)
        assertEquals(CheckStatus.Skipped, state.of(SelfCheck.DEVICE).status)
        assertEquals(Fix.OutOfTime, state.of(SelfCheck.DEVICE).fix)
        assertEquals(0, state.failed)
    }

    @Test
    fun cancellationLeavesNoPendingRows() {
        val runner = SelfCheckRunner(FakePort())
        runner.cancel()
        val state = runner.run()
        assertEquals(SelfCheckState.Phase.Cancelled, state.phase)
        assertTrue(state.results.all { it.status == CheckStatus.Skipped || it.status == CheckStatus.Failed })
        assertTrue(state.results.all { it.status != CheckStatus.Pending && it.status != CheckStatus.Running })
    }

    @Test
    fun oneLogcatLinePerItemPlusStartAndFinish() {
        val lines = mutableListOf<String>()
        SelfCheckRunner(FakePort(), onLine = lines::add).run()
        assertEquals(1 + SelfCheck.entries.size + 1, lines.size, lines.joinToString("\n"))
        assertTrue(lines.first().contains("self-check start"))
        assertTrue(lines[1].contains("[1/13] device"))
        assertTrue(lines.last().contains("self-check done"))
        assertTrue(lines.any { it.contains("[5/13] app launch") })
    }

    @Test
    fun theReportLeadsWithTheCountsAndExplainsEveryPartialAndSkip() {
        val state = run(
            FakePort(
                permissions = PermissionFacts(accessibility = AccessibilityBinding.Off),
                model = healthyModel().copy(model = "deepseek-chat"),
            ),
        )
        val zh = SelfCheckReport.render(state, "zh")
        assertTrue(zh.startsWith("自检："), zh.take(40))
        assertTrue(zh.contains("部分可用"), "the counts must mention partials")
        assertTrue(zh.contains("跳过"), "the counts must mention skips")
        assertTrue(zh.contains("needs permissions"), "a skipped item must say what it waited for")
        assertTrue(zh.contains("不是配置的 eco 模型") || zh.contains("eco 模型"), zh)
        assertTrue(zh.contains("PART"), "a partial must be visible in the list")
    }

    @Test
    fun theEnglishReportIsEnglishForItsOwnLabelsAndFixes() {
        val state = run(FakePort())
        val en = SelfCheckReport.render(state, "en")
        assertTrue(en.startsWith("Self-check:"), en.take(40))
        assertTrue(en.contains("passed"))
        assertTrue(en.contains("skipped"))
    }

    private fun healthyActions(
        tapOk: Boolean = true,
        longPressOk: Boolean = true,
        typeLatinOk: Boolean = true,
        typeCjkOk: Boolean = true,
        scrollOk: Boolean = true,
        backOk: Boolean = true,
    ) = ActionFacts(
        tapOk = tapOk,
        longPressOk = longPressOk,
        typeLatinOk = typeLatinOk,
        typeCjkOk = typeCjkOk,
        scrollOk = scrollOk,
        backOk = backOk,
        backPresses = 2,
        keyboardPressesIgnored = 1,
    )

    private fun healthyAlive(
        framesSeen: Int = 20,
        frameStallMs: Long? = 600,
        treeSeen: Int = 30,
        treeStallMs: Long? = 600,
    ) = StaysAliveFacts(
        durationMs = 15_000,
        framesSeen = framesSeen,
        frameStallMs = frameStallMs,
        treeSeen = treeSeen,
        treeStallMs = treeStallMs,
    )

    private companion object {
        fun healthyDevice(
            sdk: Int = 34,
            release: String = "14",
            wireless: Boolean? = true,
            developerOptions: Boolean? = true,
        ) = DeviceFacts(
            manufacturer = "vivo",
            model = "X100",
            androidRelease = release,
            sdk = sdk,
            abis = listOf("arm64-v8a"),
            ramBytes = 12L * 1024 * 1024 * 1024,
            screenWidth = 1080,
            screenHeight = 2400,
            wirelessDebugging = wireless,
            developerOptionsPage = developerOptions,
            appVersion = "0.0.1-t10",
        )

        fun healthyModel() = ModelFacts(
            configured = true,
            provider = "deepseek",
            model = "deepseek-v4.1-flash-eco",
            baseHost = "api.deepseek.com",
            expectedModel = "deepseek-v4.1-flash-eco",
            reachability = PlannerReachability(ok = true, httpStatus = 200, latencyMs = 120),
        )
    }
}
