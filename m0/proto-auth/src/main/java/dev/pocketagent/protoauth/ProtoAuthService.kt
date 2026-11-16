package dev.pocketagent.protoauth

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button

/**
 * M0-C prototype: an accessibility service that owns a TYPE_ACCESSIBILITY_OVERLAY
 * "capsule" and can start ApprovalActivity either from service code or from a
 * tap on the capsule. It also exposes the engine-relevant observability used by
 * the round-trip timing (rootInActiveWindow + getWindows).
 *
 * Commands arrive over a shell-friendly dynamic broadcast:
 *   adb shell am broadcast -a dev.pocketagent.protoauth.CMD \
 *       --es cmd start --es mode service --es stage q1 -p dev.pocketagent.protoauth
 */
class ProtoAuthService : AccessibilityService() {

    companion object {
        const val TAG = "PROTOAUTH"
        const val ACTION_CMD = "dev.pocketagent.protoauth.CMD"

        @Volatile
        var instance: ProtoAuthService? = null

        fun log(message: String) {
            Log.i(TAG, message)
        }

        fun windowTypeName(type: Int): String = when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> "TYPE_APPLICATION"
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "TYPE_INPUT_METHOD"
            AccessibilityWindowInfo.TYPE_SYSTEM -> "TYPE_SYSTEM"
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "TYPE_ACCESSIBILITY_OVERLAY"
            AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "TYPE_MAGNIFICATION_OVERLAY"
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "TYPE_SPLIT_SCREEN_DIVIDER"
            AccessibilityWindowInfo.TYPE_WINDOW_CONTROL -> "TYPE_WINDOW_CONTROL"
            else -> "unknown($type)"
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var capsule: Button? = null

    @Volatile
    private var watchTarget: String? = null

    @Volatile
    private var watchStartNanos: Long = 0L

    @Volatile
    private var lastWatchedPackage: String? = null

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val command = intent.getStringExtra("cmd") ?: return
            log("cmd command=$command extras=${intent.extras?.keySet()?.joinToString(",")}")
            when (command) {
                "start" -> startApproval(
                    mode = intent.getStringExtra("mode") ?: "service",
                    stage = intent.getStringExtra("stage") ?: "q1",
                )
                "windows" -> logWindows("manual")
                "remove-overlay" -> removeCapsule()
                "add-overlay" -> addCapsule()
                "status" -> log(
                    "status foreground=${foregroundPackage()} windows=${windowsSummary()}",
                )
                else -> log("cmd-unknown command=$command")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        log("svc-connected package=$packageName pid=${android.os.Process.myPid()} " +
            "canRetrieveWindowContent=${serviceInfo?.canRetrieveWindowContent} " +
            "flags=${serviceInfo?.flags}")
        registerCommandReceiver()
        addCapsule()
        handler.postDelayed({ logWindows("svc-connected") }, 300)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val event = event ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                log("fg-event pkg=${event.packageName} cls=${event.className} " +
                    "foreground=${foregroundPackage()}")
            AccessibilityEvent.TYPE_WINDOWS_CHANGED ->
                log("windows-changed foreground=${foregroundPackage()} summary=${windowsSummary()}")
        }
    }

    override fun onInterrupt() {
        log("svc-interrupt")
    }

    override fun onDestroy() {
        log("svc-destroy")
        instance = null
        handler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(commandReceiver)
        } catch (_: Throwable) {
        }
        capsule?.let { view ->
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    private fun registerCommandReceiver() {
        val filter = IntentFilter(ACTION_CMD)
        registerReceiver(commandReceiver, filter, Context.RECEIVER_EXPORTED)
        log("cmd-receiver-registered action=$ACTION_CMD")
    }

    private fun addCapsule() {
        if (capsule != null) return
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val button = Button(this).apply {
            text = "Approve"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(0x33, 0x66, 0xCC))
            setOnClickListener {
                log("overlay-tap package=$packageName foreground=${foregroundPackage()}")
                startApproval(mode = "overlay", stage = "q1")
            }
        }
        val params = WindowManager.LayoutParams(
            340,
            170,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 240
            title = "ProtoAuthCapsule"
        }
        try {
            windowManager.addView(button, params)
            capsule = button
            log("overlay-add-ok type=${params.type}(${windowTypeName(params.type)}) " +
                "x=${params.x} y=${params.y} w=${params.width} h=${params.height}")
        } catch (t: Throwable) {
            log("overlay-add-FAIL ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun removeCapsule() {
        val view = capsule ?: run {
            log("overlay-remove noop")
            return
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view)
            capsule = null
            log("overlay-remove-ok")
        } catch (t: Throwable) {
            log("overlay-remove-FAIL ${t.javaClass.name}: ${t.message}")
        }
        handler.postDelayed({ logWindows("overlay-removed") }, 300)
    }

    private fun startApproval(mode: String, stage: String) {
        val target = foregroundPackage() ?: "unknown"
        log("start-request mode=$mode stage=$stage target=$target windows=${windowsSummary()}")
        val intent = Intent(this, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra("mode", mode)
            putExtra("stage", stage)
            putExtra("target", target)
        }
        try {
            startActivity(intent)
            log("start-ok mode=$mode stage=$stage intentFlags=NEW_TASK|EXCLUDE_FROM_RECENTS")
        } catch (t: Throwable) {
            log("start-fail mode=$mode ${t.javaClass.name}: ${t.message}")
        }
        handler.postDelayed({ logWindows("after-start-$mode") }, 700)
    }

    /** Called by ApprovalActivity immediately after finish() is invoked. */
    fun beginForegroundWatch(target: String, finishNanos: Long) {
        watchTarget = target
        watchStartNanos = finishNanos
        lastWatchedPackage = null
        log("q3-watch-start target=$target finishAtNanos=$finishNanos")
        handler.removeCallbacks(watchRunnable)
        handler.post(watchRunnable)
    }

    private val watchRunnable = object : Runnable {
        override fun run() {
            val target = watchTarget ?: return
            val elapsedMs = (System.nanoTime() - watchStartNanos) / 1_000_000L
            val foreground = foregroundPackage()
            if (foreground != lastWatchedPackage) {
                lastWatchedPackage = foreground
                log("q3-poll pkg=$foreground elapsedMs=$elapsedMs")
            }
            if (foreground == target) {
                log("q3-foreground target=$target observed=$foreground afterFinishMs=$elapsedMs " +
                    "windows=${windowsSummary()}")
                logWindows("q3-foreground")
                watchTarget = null
                handler.removeCallbacks(this)
                return
            }
            if (elapsedMs > 5000) {
                log("q3-timeout target=$target last=$foreground afterFinishMs=$elapsedMs")
                logWindows("q3-timeout")
                watchTarget = null
                return
            }
            handler.postDelayed(this, 20)
        }
    }

    private fun foregroundPackage(): String? {
        val root = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        root?.packageName?.toString()?.let { return it }
        return try {
            windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun safeWindows(): List<AccessibilityWindowInfo> =
        try {
            windows ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

    private fun windowsSummary(): String = safeWindows().joinToString(";") { window ->
        val pkg = try {
            window.root?.packageName?.toString()
        } catch (_: Throwable) {
            null
        } ?: "?"
        "id=${window.id},type=${window.type}(${windowTypeName(window.type)}),pkg=$pkg," +
            "active=${window.isActive},focused=${window.isFocused},layer=${window.layer}"
    }

    fun logWindows(reason: String) {
        val list = safeWindows()
        log("win-snapshot reason=$reason count=${list.size} foreground=${foregroundPackage()}")
        for (window in list) {
            val rect = Rect()
            window.getBoundsInScreen(rect)
            val pkg = try {
                window.root?.packageName?.toString()
            } catch (_: Throwable) {
                null
            } ?: "?"
            val cls = try {
                window.root?.className?.toString()
            } catch (_: Throwable) {
                null
            } ?: "?"
            log("win reason=$reason id=${window.id} type=${window.type}(${windowTypeName(window.type)}) " +
                "pkg=$pkg cls=$cls active=${window.isActive} focused=${window.isFocused} " +
                "layer=${window.layer} bounds=$rect")
        }
    }
}
