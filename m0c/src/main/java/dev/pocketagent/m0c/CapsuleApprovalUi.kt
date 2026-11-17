package dev.pocketagent.m0c

import android.graphics.Color
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import dev.pocketagent.contracts.Approval
import org.json.JSONArray

/**
 * Plain-View placeholder capsule: a horizontal row of Allow / Deny / Stop at a
 * fixed position. Deliberately ugly; the layout is not the deliverable.
 *
 * Fixed geometry is part of the E2E harness: 720x170 px at (20, 200); button
 * centers are (140, 285), (380, 285), (620, 285) on the emulator.
 */
class CapsuleApprovalUi(private val service: M0cService) : ApprovalUi {
    companion object {
        const val LEFT = 20
        const val TOP = 200
        const val WIDTH = 720
        const val HEIGHT = 170
        const val ALLOW_X = 140
        const val DENY_X = 380
        const val STOP_X = 620
        const val BUTTON_Y = TOP + HEIGHT / 2
    }

    private var root: LinearLayout? = null

    override fun showApproval(approval: Approval, actions: ApprovalActions) {
        service.onMain {
            val row = ensureRow()
            (row.findViewById<Button>(1)).text = "Allow"
            (row.findViewById<Button>(2)).text = "Deny"
            (row.findViewById<Button>(3)).text = "Stop"
            row.findViewById<Button>(1).setOnClickListener {
                Log.i(M0cService.TAG, "capsule-tap allow approval=${approval.approvalId}")
                service.recorder.record("capsule-tap", mapOf("action" to "allow", "scenario" to service.currentScenarioName))
                actions.allow()
            }
            row.findViewById<Button>(2).setOnClickListener {
                Log.i(M0cService.TAG, "capsule-tap deny approval=${approval.approvalId}")
                service.recorder.record("capsule-tap", mapOf("action" to "deny", "scenario" to service.currentScenarioName))
                actions.deny()
            }
            row.findViewById<Button>(3).setOnClickListener {
                Log.i(M0cService.TAG, "capsule-tap stop approval=${approval.approvalId}")
                service.recorder.record("capsule-tap", mapOf("action" to "stop", "scenario" to service.currentScenarioName))
                actions.stop()
            }
            service.agentEvent(
                "agent-approval",
                mapOf(
                    "app" to approval.action.target.pkg,
                    "to" to approval.effectDigest.recipient,
                    "body" to approval.effectDigest.body,
                ),
            )
            service.agentEvent(
                "agent-approval",
                mapOf(
                    "app" to approval.action.target.pkg,
                    "to" to approval.effectDigest.recipient,
                    "body" to approval.effectDigest.body,
                ),
            )
            row.visibility = View.VISIBLE
            row.post {
                val allow = center(row.findViewById(1))
                val deny = center(row.findViewById(2))
                val stop = center(row.findViewById(3))
                service.recorder.record(
                    "ui-capsule",
                    mapOf(
                        "scenario" to service.currentScenarioName,
                        "approvalId" to approval.approvalId,
                        "recipient" to approval.effectDigest.recipient,
                        "body" to approval.effectDigest.body,
                        "allowXY" to JSONArray(listOf(allow.first, allow.second)),
                        "denyXY" to JSONArray(listOf(deny.first, deny.second)),
                        "stopXY" to JSONArray(listOf(stop.first, stop.second)),
                    ),
                )
                service.recorder.record(
                    "capsule-coords",
                    mapOf(
                        "allowXY" to JSONArray(listOf(allow.first, allow.second)),
                        "denyXY" to JSONArray(listOf(deny.first, deny.second)),
                        "stopXY" to JSONArray(listOf(stop.first, stop.second)),
                    ),
                )
            }
        }
    }

    override fun showDemo(text: String, actions: ApprovalActions) {
        service.onMain {
            val row = ensureRow()
            (row.findViewById<Button>(1)).text = "Allow"
            (row.findViewById<Button>(2)).text = "Deny"
            (row.findViewById<Button>(3)).text = "Stop"
            row.findViewById<Button>(1).setOnClickListener { actions.allow() }
            row.findViewById<Button>(2).setOnClickListener { actions.deny() }
            row.findViewById<Button>(3).setOnClickListener { actions.stop() }
            row.visibility = View.VISIBLE
            service.recorder.record("ui-demo", mapOf("text" to text))
        }
    }

    override fun hide() {
        service.onMain {
            root?.visibility = View.GONE
        }
    }

    fun destroy() {
        service.onMain {
            root?.let { view ->
                runCatching { service.windowManager.removeView(view) }
                root = null
            }
        }
    }

    private fun center(view: View): Pair<Int, Int> {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Pair(location[0] + view.width / 2, location[1] + view.height / 2)
    }

    private fun ensureRow(): LinearLayout {
        root?.let { return it }
        val windowManager = service.windowManager
        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(230, 0x22, 0x22, 0x22))
            setPadding(6, 6, 6, 6)
            addView(makeButton(1, "Allow"))
            addView(makeButton(2, "Deny"))
            addView(makeButton(3, "Stop"))
        }
        val params = WindowManager.LayoutParams(
            WIDTH,
            HEIGHT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = LEFT
            y = TOP
            title = "M0cCapsule"
        }
        runCatching { windowManager.addView(row, params) }
            .onFailure { Log.e(M0cService.TAG, "capsule-add-failed", it) }
        root = row
        return row
    }

    private fun makeButton(id: Int, label: String): Button =
        Button(service).apply {
            this.id = id
            text = label
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(0x33, 0x66, 0xCC))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = 4
                marginEnd = 4
            }
        }
}
