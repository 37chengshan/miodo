package dev.pocketagent.appui.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.pocketagent.appui.R
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.secrets.AndroidKeystoreCrypto
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Pure JVM-testable ZIP backup & restore engine derived from Mika's `BackupEngine.kt`.
 *
 * Security invariants:
 * - Strictly excludes wireless ADB pairing keys/certs (`noBackupFilesDir/adb/`, `adbkey*`, `adb_pairing*`).
 * - Decrypts secrets only into the user-requested export payload, and on import re-encrypts every credential
 *   using the target device's local [AndroidKeystoreCrypto] before persisting.
 */
object BackupEngine {
    const val SCHEMA = "miodo.backup/1"
    private const val MANIFEST_ENTRY = "manifest.json"
    private val PREF_FILES = listOf(
        "app",
        "pocket_agent_look",
        "pocket_agent_names",
        "miodo_ui_prefs",
        "voice_settings",
        "model_providers",
    )
    private val SENSITIVE_EXCLUDED_PATTERNS = listOf(
        "adb",
        "adbkey",
        "adb_pairing",
        "wireless_adb",
        "pairing_key",
    )

    fun isExcludedPath(relativePath: String): Boolean {
        val norm = relativePath.lowercase().replace('\\', '/')
        return SENSITIVE_EXCLUDED_PATTERNS.any { pattern ->
            norm.contains("/$pattern") || norm.startsWith(pattern) || norm.contains(pattern)
        }
    }

    /**
     * Builds a sanitized export JSON payload, explicitly scrubbing any wireless ADB pairing private key material.
     */
    fun buildExportPayload(
        modelConfigsJson: String,
        wirelessAdbPrivateKey: String? = null,
        apiKeys: Map<String, String> = emptyMap(),
        prefs: Map<String, Map<String, Any?>> = emptyMap(),
    ): String {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("exportedAtMs", System.currentTimeMillis())
        root.put("modelConfig", runCatching { JSONObject(modelConfigsJson) }.getOrElse { modelConfigsJson })

        val creds = JSONObject()
        apiKeys.forEach { (slot, value) ->
            if (!isExcludedPath(slot) && value.isNotBlank()) {
                creds.put(slot, value)
            }
        }
        root.put("credentials", creds)

        val prefsObj = JSONObject()
        prefs.forEach { (file, values) ->
            if (!isExcludedPath(file)) {
                val pJson = JSONObject()
                values.forEach { (k, v) ->
                    if (!isExcludedPath(k) && v != null && v != wirelessAdbPrivateKey) {
                        pJson.put(k, v)
                    }
                }
                prefsObj.put(file, pJson)
            }
        }
        root.put("prefs", prefsObj)

        val raw = root.toString(2)
        return if (!wirelessAdbPrivateKey.isNullOrBlank()) {
            raw.replace(wirelessAdbPrivateKey, "")
        } else {
            raw
        }
    }

    fun hasCredentials(payloadJson: String): Boolean {
        val root = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return false
        val creds = root.optJSONObject("credentials") ?: return false
        return creds.length() > 0
    }

    fun exportToZip(context: Context, out: OutputStream, includeSecrets: Boolean = false): ExportSummary {
        val app = context.applicationContext
        val prefsData = linkedMapOf<String, Map<String, Any?>>()
        PREF_FILES.forEach { name ->
            val map = app.getSharedPreferences(name, Context.MODE_PRIVATE).all
                .filterKeys { !isExcludedPath(it) }
            if (map.isNotEmpty()) prefsData[name] = map
        }

        val providerStore = ProviderSettingsStore.forApp(app)
        val modelState = providerStore.read()
        val apiKeys = linkedMapOf<String, String>()
        if (includeSecrets) {
            modelState.accounts.forEach { acc ->
                val pair = providerStore.pair(acc.id)
                val readable = (pair?.key as? SecretState.Readable)?.value
                if (!readable.isNullOrBlank()) {
                    apiKeys["account:${acc.id}"] = readable
                }
            }
            val voiceSecrets = ModelStorage.secrets(app)
            voiceSecrets.get(SecretStore.ASR)?.takeIf { it.isNotBlank() }?.let { apiKeys[SecretStore.ASR] = it }
            voiceSecrets.get(SecretStore.LLM)?.takeIf { it.isNotBlank() }?.let { apiKeys[SecretStore.LLM] = it }
        }

        val modelJson = app.getSharedPreferences(ProviderSettingsStore.PREFS, Context.MODE_PRIVATE)
            .getString("provider_settings_v1", null)
            ?: JSONObject().toString()

        val manifestJson = buildExportPayload(
            modelConfigsJson = modelJson,
            apiKeys = apiKeys,
            prefs = prefsData,
        )

        var fileCount = 1
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(manifestJson.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            // Include routes & non-ADB app data files safely (strictly skip noBackupFilesDir/adb)
            listOf("routes", "memory").forEach { dirName ->
                val dir = File(app.filesDir, dirName)
                if (dir.isDirectory) {
                    dir.walkTopDown()
                        .filter { it.isFile }
                        .forEach { file ->
                            val rel = "$dirName/${file.relativeTo(dir).path.replace('\\', '/')}"
                            if (!isExcludedPath(rel)) {
                                zip.putNextEntry(ZipEntry("files/$rel"))
                                file.inputStream().use { it.copyTo(zip) }
                                zip.closeEntry()
                                fileCount++
                            }
                        }
                }
            }
        }
        return ExportSummary(fileCount = fileCount, credentialCount = apiKeys.size)
    }

    fun inspectZipManifest(input: InputStream): String? {
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == MANIFEST_ENTRY) {
                    return zip.readBytes().toString(Charsets.UTF_8)
                }
                entry = zip.nextEntry
            }
        }
        return null
    }

    /**
     * Restores prefs, routes, and re-encrypts any imported API keys with local KeyStore.
     */
    fun importFromZip(
        context: Context,
        input: InputStream,
        secretCryptoFactory: () -> dev.pocketagent.secrets.SecretCrypto = { AndroidKeystoreCrypto() },
    ): ImportSummary {
        val app = context.applicationContext
        var manifestRaw: String? = null
        var restoredFiles = 0

        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                if (!entry.isDirectory && !name.contains("..") && !isExcludedPath(name)) {
                    if (name == MANIFEST_ENTRY) {
                        manifestRaw = zip.readBytes().toString(Charsets.UTF_8)
                    } else if (name.startsWith("files/")) {
                        val rel = name.removePrefix("files/")
                        if (rel.startsWith("routes/") || rel.startsWith("memory/")) {
                            val target = File(app.filesDir, rel)
                            if (target.canonicalPath.startsWith(app.filesDir.canonicalPath)) {
                                target.parentFile?.mkdirs()
                                target.writeBytes(zip.readBytes())
                                restoredFiles++
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }

        val manifest = JSONObject(requireNotNull(manifestRaw) { "Missing $MANIFEST_ENTRY in backup archive" })
        val prefsObj = manifest.optJSONObject("prefs")
        if (prefsObj != null) {
            val keys = prefsObj.keys()
            while (keys.hasNext()) {
                val prefName = keys.next()
                if (prefName !in PREF_FILES || isExcludedPath(prefName)) continue
                val mapObj = prefsObj.optJSONObject(prefName) ?: continue
                val editor = app.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit()
                val kIter = mapObj.keys()
                while (kIter.hasNext()) {
                    val k = kIter.next()
                    if (isExcludedPath(k)) continue
                    when (val v = mapObj.opt(k)) {
                        is Boolean -> editor.putBoolean(k, v)
                        is Int -> editor.putInt(k, v)
                        is Long -> editor.putLong(k, v)
                        is Float -> editor.putFloat(k, v)
                        is Double -> editor.putFloat(k, v.toFloat())
                        is String -> editor.putString(k, v)
                        is JSONArray -> {
                            val set = mutableSetOf<String>()
                            for (i in 0 until v.length()) set += v.optString(i)
                            editor.putStringSet(k, set)
                        }
                    }
                }
                editor.commit()
            }
        }

        var reencryptedSecrets = 0
        val credsObj = manifest.optJSONObject("credentials")
        if (credsObj != null && credsObj.length() > 0) {
            val secretStore = SecretStore(
                PrefsKeyValueStore(app.getSharedPreferences("pocket_agent_secrets", Context.MODE_PRIVATE)),
                secretCryptoFactory(),
            )
            val providerStore = ProviderSettingsStore.forApp(app)
            val modelState = providerStore.read()
            val cKeys = credsObj.keys()
            while (cKeys.hasNext()) {
                val slot = cKeys.next()
                val rawSecret = credsObj.optString(slot).orEmpty()
                if (rawSecret.isBlank() || isExcludedPath(slot)) continue
                if (slot.startsWith("account:")) {
                    val accountId = slot.removePrefix("account:")
                    val acc = modelState.account(accountId)
                    if (acc != null) {
                        providerStore.saveAccount(acc, typedKey = rawSecret)
                        reencryptedSecrets++
                    }
                } else {
                    secretStore.put(slot, rawSecret)
                    reencryptedSecrets++
                }
            }
        }

        return ImportSummary(restoredFiles = restoredFiles, reencryptedSecrets = reencryptedSecrets)
    }

    data class ExportSummary(val fileCount: Int, val credentialCount: Int)
    data class ImportSummary(val restoredFiles: Int, val reencryptedSecrets: Int)
}

/**
 * Backup & restore page (`BackupEngine` UI shell), matching callable object semantics for E2E & Settings.
 */
object BackupPage {
    fun buildExportPayload(
        modelConfigsJson: String,
        wirelessAdbPrivateKey: String? = null,
        apiKeys: Map<String, String> = emptyMap(),
    ): String = BackupEngine.buildExportPayload(modelConfigsJson, wirelessAdbPrivateKey, apiKeys)

    fun requiresStrongConfirmationForImport(): Boolean = true

    @Composable
    operator fun invoke(onBack: () -> Unit) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var status by remember { mutableStateOf<String?>(null) }
        var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
        var importHasKeys by remember { mutableStateOf(false) }

        val exportSuccessMsg = stringResource(R.string.backup_export_ok)
        val exportFailMsg = stringResource(R.string.backup_export_fail)
        val importSuccessMsg = stringResource(R.string.backup_import_ok)
        val importFailMsg = stringResource(R.string.backup_import_fail)

        val createZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { out ->
                            // tt 11-30: a backup never carries API keys; the owner re-enters them after a restore.
                            BackupEngine.exportToZip(ctx, out, includeSecrets = false)
                        } ?: error("Cannot open output stream")
                    }
                }
                status = res.fold(
                    onSuccess = { String.format(exportSuccessMsg, it.fileCount, it.credentialCount) },
                    onFailure = { exportFailMsg },
                )
            }
        }

        val openZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val hasKeys = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openInputStream(uri)?.use { BackupEngine.inspectZipManifest(it) }
                            ?.let { BackupEngine.hasCredentials(it) } ?: false
                    }.getOrDefault(false)
                }
                importHasKeys = hasKeys
                pendingImportUri = uri
            }
        }

        GroupedPage(stringResource(R.string.settings_backup), onBack) {
            Section(
                header = stringResource(R.string.backup_export_section),
                footer = stringResource(R.string.backup_export_footer),
            ) {
                SettingRow(
                    title = stringResource(R.string.backup_export_action),
                    sub = stringResource(R.string.backup_export_sub),
                    icon = Glyph.Share,
                    iconTone = IconTone.Blue,
                    last = true,
                    onClick = { createZipLauncher.launch("miodo-backup.zip") },
                )
            }

            Section(
                header = stringResource(R.string.backup_import_section),
                footer = stringResource(R.string.backup_import_footer),
            ) {
                SettingRow(
                    title = stringResource(R.string.backup_import_action),
                    sub = stringResource(R.string.backup_import_sub),
                    icon = Glyph.Layers,
                    iconTone = IconTone.Amber,
                    last = true,
                    onClick = { openZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                )
            }

            status?.let { msg ->
                Spacer(Modifier.height(Space.m))
                Section(footer = msg) {}
            }
        }

        val uriToRestore = pendingImportUri
        if (uriToRestore != null) {
            ConfirmCard(
                title = stringResource(R.string.backup_import_confirm_title),
                body = stringResource(
                    if (importHasKeys) R.string.backup_import_confirm_with_keys
                    else R.string.backup_import_confirm_no_keys,
                ),
                confirm = stringResource(R.string.backup_import_confirm_btn),
                cancel = stringResource(R.string.cancel),
                onConfirm = {
                    pendingImportUri = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                ctx.contentResolver.openInputStream(uriToRestore)?.use { input ->
                                    BackupEngine.importFromZip(ctx, input)
                                } ?: error("Cannot open backup stream")
                            }
                        }
                        status = res.fold(
                            onSuccess = { String.format(importSuccessMsg, it.restoredFiles, it.reencryptedSecrets) },
                            onFailure = { importFailMsg },
                        )
                    }
                },
                onCancel = { pendingImportUri = null },
            )
        }
    }
}
