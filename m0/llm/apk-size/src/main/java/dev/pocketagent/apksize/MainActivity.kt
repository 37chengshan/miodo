package dev.pocketagent.apksize

import android.app.Activity
import android.os.Bundle
import android.util.Log
import java.util.concurrent.Executors

/**
 * Runs the flavor's LlmRunner once on launch and logs everything under tag M0D.
 * There is deliberately no UI: this spike measures APKs and checks a real call.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val endpoint = intent?.getStringExtra(EXTRA_ENDPOINT) ?: DEFAULT_ENDPOINT
        val model = intent?.getStringExtra(EXTRA_MODEL) ?: DEFAULT_MODEL
        Log.i(TAG, "activity-create pid=${android.os.Process.myPid()} sdk=${android.os.Build.VERSION.SDK_INT} endpoint=$endpoint model=$model")
        executor.execute {
            Log.i(TAG, "runner-start")
            try {
                LlmRunner.run(endpoint, model) { line -> Log.i(TAG, line) }
            } catch (t: Throwable) {
                Log.e(TAG, "runner-crash ${t.javaClass.name}: ${t.message}", t)
            }
            Log.i(TAG, "runner-end")
        }
    }

    private companion object {
        const val TAG = "M0D"

        /** Coordinator-specified OCX endpoint (the emulator's host loopback). */
        const val DEFAULT_ENDPOINT = "http://10.0.2.2:10100/v1/"

        /** Coordinator-specified model. */
        const val DEFAULT_MODEL = "Opendsign/deepseek-v4.1-flash-eco"

        /** Test affordances: `am start ... --es endpoint ... --es model ...`. */
        const val EXTRA_ENDPOINT = "endpoint"
        const val EXTRA_MODEL = "model"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "m0d-runner") }
    }
}
