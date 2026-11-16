package dev.pocketagent.protoauth

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.TextView

/**
 * M0-C prototype approval surface. It is started with NEW_TASK and its own
 * taskAffinity, shows a BiometricPrompt (BIOMETRIC_STRONG | DEVICE_CREDENTIAL),
 * and finishes straight back into whatever app was underneath.
 */
class ApprovalActivity : Activity() {

    companion object {
        private const val TAG = ProtoAuthService.TAG
        private const val AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        private fun log(message: String) = ProtoAuthService.log(message)

        private fun canName(value: Int): String = when (value) {
            BiometricManager.BIOMETRIC_SUCCESS -> "BIOMETRIC_SUCCESS"
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "BIOMETRIC_ERROR_HW_UNAVAILABLE"
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "BIOMETRIC_ERROR_NONE_ENROLLED"
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "BIOMETRIC_ERROR_NO_HARDWARE"
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED ->
                "BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED"
            BiometricManager.BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE ->
                "BIOMETRIC_ERROR_IDENTITY_CHECK_NOT_ACTIVE"
            BiometricManager.BIOMETRIC_ERROR_NOT_ENABLED_FOR_APPS ->
                "BIOMETRIC_ERROR_NOT_ENABLED_FOR_APPS"
            else -> "UNKNOWN($value)"
        }

        private fun errorName(value: Int): String = when (value) {
            BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "ERROR_HW_UNAVAILABLE"
            BiometricPrompt.BIOMETRIC_ERROR_UNABLE_TO_PROCESS -> "ERROR_UNABLE_TO_PROCESS"
            BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT -> "ERROR_TIMEOUT"
            BiometricPrompt.BIOMETRIC_ERROR_NO_SPACE -> "ERROR_NO_SPACE"
            BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> "ERROR_CANCELED"
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT -> "ERROR_LOCKOUT"
            BiometricPrompt.BIOMETRIC_ERROR_VENDOR -> "ERROR_VENDOR"
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT -> "ERROR_LOCKOUT_PERMANENT"
            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> "ERROR_USER_CANCELED"
            BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS -> "ERROR_NO_BIOMETRICS"
            BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT -> "ERROR_HW_NOT_PRESENT"
            BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL -> "ERROR_NO_DEVICE_CREDENTIAL"
            BiometricPrompt.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> "ERROR_SECURITY_UPDATE_REQUIRED"
            else -> "UNKNOWN($value)"
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var authStarted = false
    private var stage = "q1"
    private var mode = "service"
    private var target = "unknown"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra("mode") ?: "service"
        stage = intent.getStringExtra("stage") ?: "q1"
        target = intent.getStringExtra("target") ?: "unknown"
        setContentView(
            TextView(this).apply {
                text = "Approval pending"
                textSize = 22f
                gravity = Gravity.CENTER
            },
        )
        log(
            "activity-create mode=$mode stage=$stage target=$target taskId=$taskId " +
                "isTaskRoot=$isTaskRoot windowType=${window.attributes.type}(TYPE_APPLICATION)",
        )
    }

    override fun onResume() {
        super.onResume()
        log("activity-resume mode=$mode stage=$stage taskId=$taskId")
        handler.postDelayed(
            { ProtoAuthService.instance?.logWindows("activity-visible-$stage") },
            400,
        )
        when (stage) {
            "q1" -> handler.postDelayed(
                {
                    log("activity-finish-q1 taskId=$taskId")
                    finish()
                },
                1200,
            )
            "auth", "q4" -> handler.postDelayed({ startAuthentication() }, 400)
        }
    }

    override fun onDestroy() {
        log("activity-destroy mode=$mode stage=$stage isFinishing=$isFinishing")
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun startAuthentication() {
        if (authStarted) return
        authStarted = true

        val keyguard = getSystemService(KeyguardManager::class.java)
        val biometricManager = getSystemService(BiometricManager::class.java)
        val can = biometricManager.canAuthenticate(AUTHENTICATORS)
        log(
            "q4-canAuthenticate authenticators=BIOMETRIC_STRONG|DEVICE_CREDENTIAL " +
                "result=$can(${canName(can)}) isDeviceSecure=${keyguard?.isDeviceSecure} " +
                "isKeyguardSecure=${keyguard?.isKeyguardSecure}",
        )

        val prompt = try {
            BiometricPrompt.Builder(this)
                .setTitle("Approve action")
                .setSubtitle("ProtoAuth M0-C")
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build()
        } catch (t: Throwable) {
            log("q2-prompt-build-FAIL ${t.javaClass.name}: ${t.message}")
            handler.postDelayed({ finish() }, 300)
            return
        }

        try {
            prompt.authenticate(CancellationSignal(), mainExecutor, callback)
            log("q2-authenticate-called stage=$stage canAuthenticate=$can")
        } catch (t: Throwable) {
            log("q2-authenticate-FAIL ${t.javaClass.name}: ${t.message}")
            handler.postDelayed({ finish() }, 300)
        }

        if (stage == "q4") {
            // Q4 is a capability probe: always clean up even if the system shows nothing.
            handler.postDelayed(
                {
                    log("q4-auto-finish")
                    finish()
                },
                2500,
            )
        }
    }

    private val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            log(
                "q2-auth-error code=$errorCode(${errorName(errorCode)}) msg=$errString " +
                    "atNanos=${System.nanoTime()}",
            )
            handler.postDelayed({ finish() }, 150)
        }

        override fun onAuthenticationFailed() {
            log("q2-auth-failed atNanos=${System.nanoTime()}")
        }

        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            log(
                "q2-auth-success authenticationType=${result.authenticationType} " +
                    "atNanos=${System.nanoTime()}",
            )
            ProtoAuthService.instance?.logWindows("q3-before-finish")
            val finishAt = System.nanoTime()
            log("q3-finish-called target=$target finishAtNanos=$finishAt")
            ProtoAuthService.instance?.beginForegroundWatch(target, finishAt)
            finish()
        }
    }
}
