package dev.pocketagent.m0host

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { textSize = 16f }
        val open = Button(this).apply {
            text = "打开无障碍设置"
            // Own task: inside our task the settings page is destroyed with our back stack (see m0/findings.md).
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            addView(status)
            addView(open)
        })
    }

    override fun onStop() {
        Log.i("M0Life", "activity onStop")
        super.onStop()
    }

    override fun onDestroy() {
        Log.i("M0Life", "activity onDestroy")
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        Log.i("M0Life", "activity onResume service=${HostService.instance != null}")
        val on = HostService.instance != null
        status.text = if (on) {
            "M0 测量服务：已连接 ✅\n\n现在由电脑通过 adb 发命令。"
        } else {
            "M0 测量服务：未开启\n\n在 设置 → 无障碍 → 已下载的应用 里打开「pocket-agent M0」。"
        }
    }
}
