package dev.pocketagent.agentdemo

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.FixedPlanner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState

class ProbeActivity : Activity() {
    private lateinit var session: EngineSession
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val s = session.state.value
            val task = s.rows.lastOrNull { it is Row.Task } as? Row.Task
            status.text = buildString {
                append("STATE=").append(task?.state ?: "none").append('\n')
                append("WAITING=").append(s.waiting?.javaClass?.simpleName ?: "none").append('\n')
                append("ROWS=").append(s.rows.size).append('\n')
                task?.steps?.forEach { append(it.state).append(' ').append(it.text).append('\n') }
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = EngineSession(this, FixedPlanner())
        status = TextView(this).apply { textSize = 14f }
        setContentView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(status) })
        handler.post(tick)
        handler.postDelayed({ session.send("给测试收件人发消息") }, 800)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        session.close()
        super.onDestroy()
    }
}
