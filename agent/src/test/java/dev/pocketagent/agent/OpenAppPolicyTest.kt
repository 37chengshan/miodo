package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review #3 (b): a single-app plan is not a licence to open any installed app. */
class OpenAppPolicyTest {

    private val plan = "com.android.settings"

    private fun decide(pkg: String, ownerNamed: Boolean = false, approved: Set<String>? = null) =
        OpenAppPolicy.decide(
            pkg = pkg,
            planPkg = plan,
            subtaskPkgs = setOf("com.tencent.mm"),
            approved = approved?.let { AllowedApps(it) },
            ownerNamed = ownerNamed,
        )

    @Test
    fun thePlansOwnAppIsAlwaysAllowed() {
        assertEquals(OpenAppPolicy.Decision.Allow, decide(plan))
    }

    @Test
    fun aSingleAppPlanRefusesAnUnnamedOtherApp() {
        val refused = decide("com.taobao.taobao")
        assertEquals(OpenAppPolicy.Decision.Refuse("not_in_plan"), refused)
    }

    @Test
    fun anAppTheOwnerNamedIsAllowedTheyAskedForIt() {
        assertEquals(OpenAppPolicy.Decision.Allow, decide("com.taobao.taobao", ownerNamed = true))
    }

    @Test
    fun anAppASubtaskNamesIsAllowed() {
        assertEquals(OpenAppPolicy.Decision.Allow, decide("com.tencent.mm"))
    }

    @Test
    fun anApprovedCardStillNarrowsTheScope() {
        assertEquals(OpenAppPolicy.Decision.Allow, decide("com.taobao.taobao", approved = setOf("com.taobao.taobao")))
        assertEquals(
            OpenAppPolicy.Decision.Refuse("not_approved"),
            decide("com.tencent.mm", approved = setOf("com.taobao.taobao")),
        )
    }

    @Test
    fun aBlankPackageIsATypedRefusal() {
        assertTrue(decide("") is OpenAppPolicy.Decision.Refuse)
    }

    @Test
    fun singleEntryEmptyPlanAllowsDynamicAppLaunchWhenEnabled() {
        for (pkg in listOf(
            "com.android.settings",
            "com.tencent.mm",
            "com.xunmeng.pinduoduo",
            "com.jingdong.app.mall",
            "com.MobileTicket",
        )) {
            assertEquals(
                "single-entry empty plan should dynamically allow $pkg",
                OpenAppPolicy.Decision.Allow,
                OpenAppPolicy.decide(
                    pkg = pkg,
                    planPkg = "",
                    subtaskPkgs = emptySet(),
                    approved = null,
                    ownerNamed = false,
                    singleEntryDynamic = true,
                ),
            )
            assertEquals(
                "default flag remains fail-closed",
                OpenAppPolicy.Decision.Refuse("not_in_plan"),
                OpenAppPolicy.decide(
                    pkg = pkg,
                    planPkg = "",
                    subtaskPkgs = emptySet(),
                    approved = null,
                    ownerNamed = false,
                ),
            )
        }
    }

    @Test
    fun singleEntryDynamicFlagNeverWidensPinnedPlanOrApprovedCard() {
        assertEquals(
            OpenAppPolicy.Decision.Refuse("not_in_plan"),
            OpenAppPolicy.decide(
                pkg = "com.taobao.taobao",
                planPkg = "com.android.settings",
                subtaskPkgs = emptySet(),
                approved = null,
                ownerNamed = false,
                singleEntryDynamic = true,
            ),
        )
        assertEquals(
            OpenAppPolicy.Decision.Refuse("not_approved"),
            OpenAppPolicy.decide(
                pkg = "com.android.settings",
                planPkg = "",
                subtaskPkgs = emptySet(),
                approved = AllowedApps(setOf("com.MobileTicket")),
                ownerNamed = false,
                singleEntryDynamic = true,
            ),
        )
    }
}
