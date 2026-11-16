package dev.pocketagent.apksize

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log

/**
 * Runs the oracle replay against the R8-minified OkHttpChatClient in this release APK.
 * Launch explicitly: `am start -n dev.pocketagent.apksize/.VerifyActivity`.
 */
class VerifyActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val release = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0
        Log.i(TAG, "verify-activity create release=$release sdk=${android.os.Build.VERSION.SDK_INT}")
        Thread({
            Log.i(TAG, "replay-start")
            try {
                ReplayRunner.run(assets) { line -> Log.i(TAG, line) }
            } catch (t: Throwable) {
                Log.e(TAG, "replay-crash ${t.javaClass.name}: ${t.message}", t)
            }
            Log.i(TAG, "replay-end")
        }, "m0d-verify").start()
    }

    private companion object {
        const val TAG = "M0D"
    }
}
