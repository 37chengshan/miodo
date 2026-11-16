package dev.pocketagent.m0c

import android.content.pm.PackageManager
import android.util.Log
import dev.pocketagent.contracts.Approval
import dev.pocketagent.m0c.ui.CapsuleButton
import dev.pocketagent.m0c.ui.CapsuleState
import dev.pocketagent.m0c.ui.Fact
import dev.pocketagent.m0c.ui.OverlayHost

/**
 * Real capsule (T5-UI): floating ball + "发送前核对" checklist card.
 * Publishes the on-screen centers of its buttons in the ui-capsule event (allowXY / denyXY / stopXY)
 * so the E2E harness never relies on fixed geometry.
 */
class BallApprovalUi(private val service: M0cService) : ApprovalUi {
    private var actions: ApprovalActions? = null
    private var pendingRecord: Map<String, Any?>? = null

    private val host: OverlayHost by lazy {
        OverlayHost(
            context = service,
            windowManager = service.windowManager,
            onAllow = { tap("allow") { it.allow() } },
            onDeny = { tap("deny") { it.deny() } },
            onStop = { tap("stop") { it.stop() } },
            onButtons = ::published,
        )
    }

    override fun showApproval(approval: Approval, actions: ApprovalActions) {
        service.onMain {
            this.actions = actions
            val d = approval.effectDigest
            pendingRecord = mapOf(
                "scenario" to service.currentScenarioName,
                "approvalId" to approval.approvalId,
                "recipient" to d.recipient,
                "body" to d.body,
            )
            host.show(
                CapsuleState.Review(
                    listOf(
                        Fact(service.getString(R.string.capsule_fact_app), appLabel(approval.targetDigest.pkg)),
                        Fact(service.getString(R.string.capsule_fact_recipient), d.recipient.ifBlank { null }),
                        Fact(service.getString(R.string.capsule_fact_body), d.body.ifEmpty { null }),
                    ),
                ),
            )
        }
    }

    override fun showDemo(text: String, actions: ApprovalActions) {
        service.onMain {
            this.actions = actions
            pendingRecord = null
            host.show(CapsuleState.Review(listOf(Fact(service.getString(R.string.capsule_fact_body), text))))
            service.recorder.record("ui-demo", mapOf("text" to text))
        }
    }

    /** Not part of ApprovalUi yet: idle/working state for the ball. */
    fun showStep(step: String, actions: ApprovalActions) {
        service.onMain {
            this.actions = actions
            pendingRecord = null
            host.show(CapsuleState.Working(step))
        }
    }

    override fun hide() {
        service.onMain { host.hide() }
    }

    fun destroy() {
        service.onMain { host.destroy() }
    }

    private fun tap(action: String, call: (ApprovalActions) -> Unit) {
        Log.i(M0cService.TAG, "capsule-tap $action")
        service.recorder.record("capsule-tap", mapOf("action" to action, "scenario" to service.currentScenarioName))
        actions?.let(call)
    }

    /** Record ui-capsule once all buttons of the review card have a position. */
    private fun published(centers: Map<CapsuleButton, Pair<Int, Int>>) {
        val base = pendingRecord ?: return
        val need = setOf(CapsuleButton.ALLOW, CapsuleButton.DENY, CapsuleButton.STOP)
        if (!centers.keys.containsAll(need)) return
        pendingRecord = null
        fun xy(b: CapsuleButton) = centers.getValue(b).let { listOf(it.first, it.second) }
        service.recorder.record(
            "ui-capsule",
            base + mapOf("allowXY" to xy(CapsuleButton.ALLOW), "denyXY" to xy(CapsuleButton.DENY), "stopXY" to xy(CapsuleButton.STOP)),
        )
    }

    private fun appLabel(pkg: String): String? = try {
        val pm = service.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
