package dev.pocketagent.m0c

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import dev.pocketagent.contracts.AuthResult

/**
 * Owner authentication surface. Own task affinity, NEW_TASK, excluded from
 * recents; finishing it reveals the target app underneath. Placeholder text UI
 * only, the real design comes later.
 */
class ApprovalActivity : Activity() {
    companion object {
        @Volatile
        var current: ApprovalActivity? = null

        private const val AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        fun finishCurrent() {
            current?.let { activity ->
                activity.runOnUiThread {
                    activity.promptSignal.cancel()
                    if (!activity.isFinishing) activity.finish()
                }
            }
        }
    }

    /**
     * Held so [finishCurrent] can cancel the system prompt. Without this the prompt keeps
     * the systemui window up after we finish, and the next task starts under a credential
     * dialog that belongs to nothing.
     */
    private val promptSignal = CancellationSignal()
    private val handler = Handler(Looper.getMainLooper())
    private var approvalId: String = ""
    private var demo = false
    private var delivered = false
    private var authStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        approvalId = intent.getStringExtra("approvalId") ?: ""
        demo = intent.getBooleanExtra("demo", false)
        val recipient = intent.getStringExtra("recipient").orEmpty()
        val body = intent.getStringExtra("body").orEmpty()
        val text = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            text = if (demo) {
                "Demo approval\n(own UI is not observable)"
            } else {
                "Approve send?\nTo: $recipient\nBody: $body"
            }
        }
        setContentView(text)
        Log.i(
            M0cService.TAG,
            "approval-activity-create id=$approvalId demo=$demo taskId=$taskId isTaskRoot=$isTaskRoot",
        )
    }

    override fun onResume() {
        super.onResume()
        if (demo) {
            handler.postDelayed({ finish() }, 8000)
            return
        }
        handler.postDelayed({ authenticate() }, 350)
    }

    override fun onDestroy() {
        if (current === this) current = null
        handler.removeCallbacksAndMessages(null)
        if (!demo && !delivered) {
            // Activity went away without a decision: safest is cancel.
            deliver(AuthResult.CANCEL, finishAfter = false)
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (!demo && !delivered) {
            deliver(AuthResult.CANCEL, finishAfter = true)
        } else {
            super.onBackPressed()
        }
    }

    private fun authenticate() {
        if (authStarted || delivered || isFinishing) return
        authStarted = true
        val keyguard = getSystemService(KeyguardManager::class.java)
        val biometricManager = getSystemService(BiometricManager::class.java)
        val can = biometricManager.canAuthenticate(AUTHENTICATORS)
        val secure = keyguard?.isDeviceSecure == true && keyguard.isKeyguardSecure
        Log.i(
            M0cService.TAG,
            "bio-canAuthenticate result=$can isDeviceSecure=${keyguard?.isDeviceSecure} " +
                "isKeyguardSecure=${keyguard?.isKeyguardSecure}",
        )
        if (can != BiometricManager.BIOMETRIC_SUCCESS || !secure) {
            deliver(AuthResult.NO_SECURE_LOCK, finishAfter = true)
            return
        }
        val prompt = try {
            BiometricPrompt.Builder(this)
                .setTitle("Approve action")
                .setSubtitle("pocket-agent M0-C")
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build()
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "bio-build-failed", t)
            deliver(AuthResult.FAIL, finishAfter = true)
            return
        }
        try {
            prompt.authenticate(promptSignal, mainExecutor, callback)
            Log.i(M0cService.TAG, "bio-prompt-start approval=$approvalId")
            M0cService.instance?.recorder?.record("bio-prompt", mapOf("approvalId" to approvalId))
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "bio-start-failed", t)
            deliver(AuthResult.FAIL, finishAfter = true)
        }
    }

    private val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            Log.i(M0cService.TAG, "bio-error code=$errorCode msg=$errString")
            val result = when (errorCode) {
                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                -> AuthResult.CANCEL

                BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
                -> AuthResult.NO_SECURE_LOCK

                else -> AuthResult.FAIL
            }
            deliver(result, finishAfter = true)
        }

        override fun onAuthenticationFailed() {
            Log.i(M0cService.TAG, "bio-failed")
        }

        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            Log.i(
                M0cService.TAG,
                "bio-success type=${result.authenticationType} approval=$approvalId",
            )
            // Measure finish() -> target observable in the observation backend.
            ApprovalSession.noteFinish(System.nanoTime())
            finish()
            deliver(AuthResult.SUCCESS, finishAfter = false)
        }
    }

    private fun deliver(result: AuthResult, finishAfter: Boolean) {
        if (delivered) return
        delivered = true
        Log.i(M0cService.TAG, "approval-result $result id=$approvalId")
        M0cService.instance?.recorder?.record(
            "auth-result",
            mapOf("approvalId" to approvalId, "result" to result.name),
        )
        ApprovalSession.deliver(approvalId, result)
        if (finishAfter && !isFinishing) finish()
    }
}
