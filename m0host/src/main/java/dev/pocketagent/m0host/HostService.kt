package dev.pocketagent.m0host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * M0 spike host. Commands arrive as broadcasts that only holders of DUMP (adb shell) can send:
 *   adb shell am broadcast -a dev.pocketagent.m0.CMD -p dev.pocketagent.m0host --es op dump
 * The summary comes back as the broadcast result data; large outputs go to files/out/.
 */
class HostService : AccessibilityService() {

    companion object {
        const val ACTION = "dev.pocketagent.m0.CMD"
        const val MAX_GESTURE_MS = 800L
        @Volatile var instance: HostService? = null
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var refs: List<AccessibilityNodeInfo> = emptyList()
    private var generation = 0

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pending = goAsync()
            worker.execute {
                val out = try {
                    handle(intent)
                } catch (t: Throwable) {
                    JSONObject().put("ok", false).put("error", t.toString())
                }
                pending.resultCode = 0
                pending.resultData = out.toString()
                pending.finish()
            }
        }
    }

    override fun onServiceConnected() {
        Log.i("M0Life", "service onServiceConnected")
        instance = this
        registerReceiver(
            receiver, IntentFilter(ACTION), "android.permission.DUMP", null, Context.RECEIVER_EXPORTED,
        )
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i("M0Life", "service onUnbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Log.i("M0Life", "service onDestroy")
        instance = null
        runCatching { unregisterReceiver(receiver) }
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { Log.i("M0Life", "service onInterrupt") }

    private fun outDir(): File = File(getExternalFilesDir(null), "out").apply { mkdirs() }

    private fun handle(i: Intent): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val r = when (val op = i.getStringExtra("op")) {
            "status" -> status()
            "nis" -> setNotImportant(i.getBooleanExtra("on", false))
            "dump" -> dump(i.getStringExtra("name") ?: "tree")
            "shot" -> shot(i.getStringExtra("name") ?: "shot", i.getIntExtra("window", -1))
            "tap" -> tap(i.getIntExtra("x", 0).toFloat(), i.getIntExtra("y", 0).toFloat())
            "swipe" -> swipe(i.getIntExtra("x1", 0), i.getIntExtra("y1", 0), i.getIntExtra("x2", 0),
                i.getIntExtra("y2", 0), i.getIntExtra("ms", 300).toLong())
            "click" -> click(i.getIntExtra("ref", -1))
            "settext" -> setText(i.getIntExtra("ref", -1), i.getStringExtra("text") ?: "")
            "ime" -> imeCommit(i.getStringExtra("text") ?: "", i.getBooleanExtra("replace", true))
            "enter" -> imeEnter(i.getIntExtra("ref", -1))
            "focus" -> JSONObject().put("ok", true).put("focus", focused())
            "global" -> global(i.getStringExtra("what") ?: "back")
            "launch" -> launch(i.getStringExtra("pkg") ?: "")
            else -> JSONObject().put("ok", false).put("error", "unknown op $op")
        }
        return r.put("ms", SystemClock.elapsedRealtime() - t0)
    }

    private fun status(): JSONObject {
        val info = serviceInfo
        return JSONObject().put("ok", true)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("includeNotImportant", info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0)
            .put("imeFlag", info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0)
            .put("isAccessibilityTool", info.isAccessibilityTool)
            .put("inputConnection", inputMethod?.currentInputConnection != null)
    }

    private fun setNotImportant(on: Boolean): JSONObject {
        val info = serviceInfo
        info.flags = if (on) info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        else info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
        serviceInfo = info
        return status()
    }

    // ---- observe ----

    private fun windowType(t: Int) = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "a11y_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "divider"
        AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "magnification"
        else -> "other$t"
    }

    private fun dump(name: String): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val wins = JSONArray()
        var total = 0
        var sensitive = 0
        var withId = 0
        val elements = JSONArray()
        for (w in windows) {
            val root = w.root
            val wr = Rect().also { w.getBoundsInScreen(it) }
            wins.put(JSONObject().put("id", w.id).put("type", windowType(w.type)).put("layer", w.layer)
                .put("active", w.isActive).put("focused", w.isFocused).put("title", w.title?.toString())
                .put("pkg", root?.packageName?.toString()).put("bounds", wr.flattenToString()))
            if (root == null) continue
            val stack = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                total++
                // API 34 introduced the per-node data-sensitivity flag; before it every node reports false.
                val sensitiveNode = Build.VERSION.SDK_INT >= 34 && n.isAccessibilityDataSensitive
                if (sensitiveNode) sensitive++
                val text = n.text?.toString()
                val desc = n.contentDescription?.toString()
                val interactive = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable
                if (!text.isNullOrBlank() || !desc.isNullOrBlank() || interactive) {
                    val b = Rect().also { n.getBoundsInScreen(it) }
                    val id = n.viewIdResourceName
                    if (id != null) withId++
                    elements.put(JSONObject().put("ref", nodes.size).put("win", w.id)
                        .put("cls", n.className?.toString()?.substringAfterLast('.'))
                        .put("text", if (n.isPassword) "***" else text).put("desc", desc)
                        .put("hint", n.hintText?.toString()).put("id", id).put("b", b.flattenToString())
                        .put("click", n.isClickable).put("edit", n.isEditable).put("scroll", n.isScrollable)
                        .put("checked", if (n.isCheckable) n.isChecked else JSONObject.NULL)
                        .put("focused", n.isFocused).put("visible", n.isVisibleToUser)
                        .put("password", n.isPassword).put("sensitive", sensitiveNode))
                    nodes.add(n)
                }
                for (k in n.childCount - 1 downTo 0) n.getChild(k)?.let { stack.add(it) }
            }
        }
        refs = nodes
        generation++
        val ms = SystemClock.elapsedRealtime() - t0
        val doc = JSONObject().put("generation", generation).put("windows", wins).put("elements", elements)
        File(outDir(), "$name.json").writeText(doc.toString())
        return JSONObject().put("ok", true).put("file", "$name.json").put("generation", generation)
            .put("windows", wins.length()).put("nodes", total).put("elements", elements.length())
            .put("withId", withId).put("sensitive", sensitive).put("treeMs", ms)
    }

    private fun shot(name: String, windowId: Int): JSONObject {
        val latch = CountDownLatch(1)
        var res: JSONObject = JSONObject().put("ok", false).put("error", "timeout")
        val cb = object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                val hw = s.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hw, s.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hw.close()
                res = if (bmp == null) JSONObject().put("ok", false).put("error", "wrap failed") else {
                    val f = File(outDir(), "$name.jpg")
                    f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                    JSONObject().put("ok", true).put("file", f.name).put("w", bmp.width).put("h", bmp.height)
                        .put("bytes", f.length())
                }
                latch.countDown()
            }
            override fun onFailure(code: Int) {
                res = JSONObject().put("ok", false).put("error", "screenshot_error_$code")
                latch.countDown()
            }
        }
        // `takeScreenshotOfWindow` is API 34; this spike must also run on the Android 13 test phone. A full-display
        // picture is the safe answer there: the host's caller receives dimensions, not a window origin.
        if (windowId >= 0 && Build.VERSION.SDK_INT >= 34) takeScreenshotOfWindow(windowId, mainExecutor, cb)
        else takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, cb)
        latch.await(5, TimeUnit.SECONDS)
        return res
    }

    // ---- act ----

    private fun gesture(path: Path, ms: Long): JSONObject {
        val dur = ms.coerceIn(1, MAX_GESTURE_MS)
        val latch = CountDownLatch(1)
        var outcome = "unknown"
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, dur)).build()
        val dispatched = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { outcome = "completed"; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { outcome = "cancelled"; latch.countDown() }
        }, null)
        if (dispatched) latch.await(dur + 2000, TimeUnit.MILLISECONDS)
        return JSONObject().put("ok", dispatched && outcome == "completed").put("dispatched", dispatched)
            .put("outcome", if (dispatched) outcome else "not_dispatched")
    }

    private fun tap(x: Float, y: Float) = gesture(Path().apply { moveTo(x, y) }, 50)

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long) =
        gesture(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, ms)

    private fun node(ref: Int): AccessibilityNodeInfo? = refs.getOrNull(ref)

    private fun click(ref: Int): JSONObject {
        val n = node(ref) ?: return JSONObject().put("ok", false).put("error", "stale or unknown ref")
        val stale = !n.refresh()
        return JSONObject().put("ok", !stale && n.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            .put("stale", stale)
    }

    private fun setText(ref: Int, text: String): JSONObject {
        val n = node(ref) ?: return JSONObject().put("ok", false).put("error", "stale or unknown ref")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val done = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        SystemClock.sleep(300)
        n.refresh()
        val back = n.text?.toString()
        return JSONObject().put("ok", done && back == text).put("performed", done).put("readback", back)
    }

    private fun focused(): JSONObject? {
        val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        return JSONObject().put("pkg", f.packageName?.toString()).put("id", f.viewIdResourceName)
            .put("cls", f.className?.toString()).put("text", if (f.isPassword) "***" else f.text?.toString())
            .put("hint", f.hintText?.toString()).put("editable", f.isEditable)
    }

    private fun imeCommit(text: String, replace: Boolean): JSONObject {
        val ic = inputMethod?.currentInputConnection
            ?: return JSONObject().put("ok", false).put("error", "no input connection")
        if (replace) ic.performContextMenuAction(android.R.id.selectAll)
        ic.commitText(text, 1, null)
        SystemClock.sleep(300)
        val f = focused()
        val back = f?.optString("text")
        return JSONObject().put("ok", back == text).put("readback", back).put("focus", f)
    }

    private fun imeEnter(ref: Int): JSONObject {
        val n = if (ref >= 0) node(ref) else findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        n ?: return JSONObject().put("ok", false).put("error", "no target")
        val ok = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return JSONObject().put("ok", ok)
    }

    private fun global(what: String): JSONObject {
        val action = when (what) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return JSONObject().put("ok", false).put("error", "unknown global $what")
        }
        return JSONObject().put("ok", performGlobalAction(action))
    }

    private fun launch(pkg: String): JSONObject {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return JSONObject().put("ok", false).put("error", "no launch intent for $pkg")
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("ok", true)
    }
}
