package dev.pocketagent.agentdemo

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.FixedPlanner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState

class ProbeActivity : Activity() {
    private lateinit var session: EngineSession
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var bStart = false
    private var bSent = false
    private val tick = object : Runnable {
        override fun run() {
            val s = session.state.value
            val task = s.rows.lastOrNull { it is Row.Task } as? Row.Task
            val text = buildString {
                append("STATE=").append(task?.state ?: "none").append('\n')
                append("WAITING=").append(s.waiting?.javaClass?.simpleName ?: "none").append('\n')
                append("LAST_REJECTED=").append(session.lastRejectedRunId ?: "none").append('\n')
                append("ROWS=").append(s.rows.size).append('\n')
                task?.steps?.forEach { append(it.state).append(' ').append(it.text).append('\n') }
            }
            status.text = text
            runCatching { File(filesDir, "probe.txt").writeText(text) }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = EngineSession(this, FixedPlanner())
        // Retired: this probe no longer broadcasts commands to the m0c debug shell.
        // The shell receiver is adb-only (DUMP); M1 coverage runs in appui.ProbeActivity.
        status = TextView(this).apply { textSize = 14f }
        setContentView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(status) })
        handler.post(tick)
        bStart = intent.getStringExtra("bStart") == "true"
        val userText = intent.getStringExtra("text") ?: "给测试收件人发消息"
        handler.postDelayed({ session.send(userText) }, 800)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        session.close()
        super.onDestroy()
    }
}
