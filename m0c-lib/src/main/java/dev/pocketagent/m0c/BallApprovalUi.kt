package dev.pocketagent.m0c

import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.pocketagent.m0c.ui.Motion
import org.json.JSONArray
import dev.pocketagent.contracts.Approval
import dev.pocketagent.m0c.ui.CapsuleButton
import dev.pocketagent.m0c.ui.CapsuleHostBridge
import dev.pocketagent.m0c.ui.CapsuleState
import dev.pocketagent.m0c.ui.DefaultCapsuleHostBridge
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
    /** Bumped on every show/hide/destroy; a delayed publication only runs if it still matches. */
    private var showSeq = 0
    /** The approval card while one is pending, so it can come back when the owner leaves the chat. */
    private var review: CapsuleState.Review? = null

    init {
        OwnChatVisibility.listener = { visible ->
            service.onMain {
                val card = review
                if (card != null) {
                    if (visible) host.hide() else host.show(card)
                } else {
                    host.syncHostState(ownChatVisible = visible)
                }
            }
        }
    }

    private val host: OverlayHost by lazy {
        OverlayHost(
            context = service,
            windowManager = service.windowManager,
            onAllow = { tap("allow") { it.allow() } },
            onDeny = { tap("deny") { it.deny() } },
            onStop = { if (review == null && stepStop != null) stepStop?.invoke() else tap("stop") { it.stop() } },
            onOpen = ::openApp,
            onButtons = ::published,
        )
    }

    /** Public permission-free accessibility overlay bridge exposed to `:appui` via [M0cService.capsuleHost]. */
    val bridge: CapsuleHostBridge by lazy {
        DefaultCapsuleHostBridge(
            model = host.hostModel,
            onStateChanged = {
                service.onMain {
                    host.syncHostState(ownChatVisible = OwnChatVisibility.visible)
                }
            },
        )
    }

    override fun showApproval(approval: Approval, actions: ApprovalActions) {
        service.onMain {
            newShow()
            this.actions = actions
            val d = approval.effectDigest
            pendingRecord = mapOf(
                "scenario" to service.currentScenarioName,
                "approvalId" to approval.approvalId,
                "recipient" to d.recipient,
                "body" to d.body,
            )
            val app = Fact(service.getString(R.string.capsule_fact_app), appLabel(approval.targetDigest.pkg))
            // 11-22: a tap that is not a send has no recipient or message; it names the control it will press, and
            // a blank recipient no longer reads as "cannot verify" with no Allow button.
            val card = if (approval.isSend) {
                CapsuleState.Review(
                    listOf(
                        app,
                        Fact(service.getString(R.string.capsule_fact_recipient), d.recipient.ifBlank { null }),
                        Fact(service.getString(R.string.capsule_fact_body), d.body.ifEmpty { null }),
                    ),
                )
            } else {
                CapsuleState.Review(
                    listOf(app, Fact(service.getString(R.string.capsule_fact_action), approval.action.target.label?.ifBlank { null })),
                    send = false,
                )
            }
            review = card
            // The chat shows its own card; the capsule's is for when the owner is elsewhere.
            if (!OwnChatVisibility.visible) host.show(card)
        }
    }

    override fun showDemo(text: String, actions: ApprovalActions) {
        service.onMain {
            newShow()
            this.actions = actions
            pendingRecord = null
            host.show(CapsuleState.Review(listOf(Fact(service.getString(R.string.capsule_fact_body), text))))
            service.recorder.record("ui-demo", mapOf("text" to text))
        }
    }

    /** What the owner's Stop does while a step shows; the approval card has its own. */
    private var stepStop: (() -> Unit)? = null

    /** A task is on the owner's own screen and they are looking at it: the step, and the way to stop. Main thread. */
    fun showStep(step: String, needsYou: Boolean, onStop: () -> Unit) {
        stepStop = onStop
        if (review != null) return
        if (host.state.value is CapsuleState.Host) return
        val next = CapsuleState.Working(step, needsYou)
        if (host.state.value != next) host.show(next)
    }

    /** The task on the owner's screen ended. Main thread. */
    fun finishStep(ok: Boolean, text: String) {
        stepStop = null
        if (review == null && host.state.value !is CapsuleState.Host) host.finish(ok, text)
    }

    /** The owner came back to the app, or the task left their screen. Main thread. */
    fun hideStep() {
        stepStop = null
        if (review == null && host.state.value is CapsuleState.Working) host.hide()
    }

    fun letThrough(on: Boolean): Boolean = host.letThrough(on)

    /** API 33 screenshot route: hide the ball for one display capture; always paired with [restoreAfterScreenshot]. */
    fun hideForScreenshot(): Boolean = host.hideForScreenshot()
    fun restoreAfterScreenshot() = host.restoreAfterScreenshot()

    /**
     * Whether the approval question is on screen right now.
     *
     * A window screenshot never contains our card, but the card *covers* the page: a picture of the target window
     * taken behind it would be the card's rectangle and the owner's unanswered question, so the capture is refused
     * while this is true (VD-1124 E1). Nothing is hidden any more.
     */
    fun reviewCardVisible(): Boolean = review != null || host.state.value is CapsuleState.Review
    fun lets(window: android.view.accessibility.AccessibilityWindowInfo): Boolean = host.lets(window)

    private fun openApp() {
        val intent = service.packageManager.getLaunchIntentForPackage(service.packageName) ?: return
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { service.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(dev.pocketagent.contracts.MAIN_DISPLAY_ID).toBundle()) }
    }

    override fun hide() {
        service.onMain {
            newShow()
            review = null
            pendingRecord = null
            // The task's end has the last word; it leaves by itself; if the unified host overlay has active state, restore it.
            if (host.state.value !is CapsuleState.Finished) {
                if (host.hostModel.state.value.phase != dev.pocketagent.m0c.ui.CapsulePhase.HIDDEN) {
                    host.syncHostState(ownChatVisible = OwnChatVisibility.visible)
                } else {
                    host.hide()
                }
            }
        }
    }

    fun destroy() {
        service.onMain {
            newShow()
            pendingRecord = null
            host.destroy()
        }
    }

    private fun newShow() {
        showSeq++
        handler.removeCallbacksAndMessages(null)
    }

    private fun tap(action: String, call: (ApprovalActions) -> Unit) {
        Log.i(M0cService.TAG, "capsule-tap $action")
        service.recorder.record("capsule-tap", mapOf("action" to action, "scenario" to service.currentScenarioName))
        actions?.let(call)
    }

    /** Record ui-capsule once all review buttons are placed and the card's enter animation has settled. */
    private fun published(placed: Set<CapsuleButton>) {
        val base = pendingRecord ?: return
        if (!placed.containsAll(NEED)) return
        pendingRecord = null
        val seq = showSeq
        handler.postDelayed({
            if (seq != showSeq) return@postDelayed // superseded by a newer show/hide: never mix approvals
            val centers = host.currentCenters()
            if (!centers.keys.containsAll(NEED)) return@postDelayed
            fun xy(b: CapsuleButton) = centers.getValue(b).let { JSONArray(listOf(it.first, it.second)) }
            val coords = mapOf("allowXY" to xy(CapsuleButton.ALLOW), "denyXY" to xy(CapsuleButton.DENY), "stopXY" to xy(CapsuleButton.STOP))
            service.recorder.record("ui-capsule", base + coords)
            service.recorder.record("capsule-coords", coords)
        }, (Motion.CARD_IN_MS + SETTLE_MS).toLong())
    }

    private companion object {
        val NEED = setOf(CapsuleButton.ALLOW, CapsuleButton.DENY, CapsuleButton.STOP)
        const val SETTLE_MS = 120
    }

    private val handler = Handler(Looper.getMainLooper())

    /**
     * The app is verified by the observed window's package; the label is cosmetic. Package visibility
     * (Android 11+) can hide the label, so fall back to the package name instead of reporting "unverified".
     */
    private fun appLabel(pkg: String): String = try {
        val pm = service.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        pkg
    }
}
