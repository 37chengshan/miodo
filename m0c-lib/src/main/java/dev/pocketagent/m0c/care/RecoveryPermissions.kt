package dev.pocketagent.m0c.care

/**
 * 首次通过配对 ADB shell 初始化自愈所需系统权限与电池白名单（参考 Mika RecoveryPermissions / BuiltinShellRecovery）。
 *
 * 严格遵守最小权限与用户门控：仅当用户已在设置中显式开启自动自愈开关时才会通过 shell 授权，绝不静默自授。
 */
object RecoveryPermissions {
    const val WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

    sealed interface GrantOutcome {
        data object AlreadyGranted : GrantOutcome
        data object ConsentDenied : GrantOutcome
        data object NoChannel : GrantOutcome
        data object Granted : GrantOutcome
        data class Failed(val detail: String) : GrantOutcome
    }

    fun isSafePackageName(packageName: String): Boolean =
        packageName.isNotEmpty() &&
            packageName.all { it.isLetterOrDigit() || it == '.' || it == '_' }

    fun grantCommands(packageName: String): List<String> {
        require(isSafePackageName(packageName)) { "unsafe package name" }
        return listOf(
            "pm grant $packageName $WRITE_SECURE_SETTINGS",
            "cmd deviceidle whitelist +$packageName",
        )
    }

    fun ensureInitialPermissions(
        packageName: String,
        alreadyGranted: Boolean,
        consentAllowed: Boolean,
        shell: ShellRunner?,
        verifyGranted: () -> Boolean = { true },
    ): GrantOutcome {
        if (alreadyGranted) return GrantOutcome.AlreadyGranted
        if (!consentAllowed) return GrantOutcome.ConsentDenied
        if (shell == null) return GrantOutcome.NoChannel
        val commands = runCatching { grantCommands(packageName) }.getOrElse {
            return GrantOutcome.Failed("invalid_package")
        }
        val grantCmd = commands.first()
        val grantOut = runCatching { shell.run(grantCmd) }.getOrElse {
            return GrantOutcome.Failed("grant:${it.javaClass.simpleName}")
        }
        if (grantOut.exitCode != null && grantOut.exitCode != 0) {
            return GrantOutcome.Failed("grant_exit_${grantOut.exitCode}:${grantOut.text.trim().take(80)}")
        }
        if (grantOut.text.contains("SecurityException", ignoreCase = true) ||
            grantOut.text.contains("Exception", ignoreCase = true) ||
            grantOut.text.contains("Error:", ignoreCase = true)
        ) {
            return GrantOutcome.Failed(grantOut.text.trim().take(80))
        }
        // 电池白名单失败不影响主权限结果，仅尽力执行
        commands.drop(1).forEach { cmd ->
            runCatching { shell.run(cmd) }
        }
        return if (verifyGranted()) {
            GrantOutcome.Granted
        } else {
            GrantOutcome.Failed("verify_not_granted")
        }
    }
}
