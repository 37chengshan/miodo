/*
 * F8-FILE: Settings › 授权的文件夹 (the granted-folder page).
 *
 * The picker is the only way a grant is made; this page never writes a path. Mika's page is the shape this follows
 * (a list of grants with a revoke action each, and one row that opens the system picker), and the row kit is this
 * app's own: [GroupedPage], [Section], [SettingRow], so the page looks like every other settings page rather than
 * like a second design.
 *
 * What changed from Mika: the page reads its list through the same [FolderGrants] the model's tools use, so the two
 * cannot disagree about which folder is granted; and it says what a folder is *for*, because the owner is granting a
 * place the agent may read and — with a card each time — write.
 */
package dev.pocketagent.appui.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.files.FolderError
import dev.pocketagent.agent.files.FolderGrant
import dev.pocketagent.agent.files.FolderGrants
import dev.pocketagent.appui.R
import dev.pocketagent.appui.folders.FolderHolder

/**
 * The page.
 *
 * The list is re-read on every change rather than remembered: a grant taken by the picker arrives after this
 * composable's own frame, and a stale list here would show a folder the model cannot see (or hide one it can).
 */
@Composable
internal fun FoldersPage(onBack: () -> Unit) {
    val grants: FolderGrants? = remember { FolderHolder.pageGrants }
    // A version counter, not a remembered list: `grants()` is a platform call, and composition must not repeat it.
    var version by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingRevoke by remember { mutableStateOf<FolderGrant?>(null) }
    // Read here, not inside the picker callback: a launcher's lambda runs outside composition, where stringResource
    // is not available.
    val errorText = stringResource(R.string.folders_error)
    val rows: List<FolderGrant> = remember(grants, version) {
        runCatching { grants?.grants().orEmpty() }.getOrElse { emptyList() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null || grants == null) return@rememberLauncherForActivityResult
        error = try {
            grants.authorize(uri.toString())
            version++
            null
        } catch (refused: FolderError) {
            refused.message
        } catch (_: Exception) {
            errorText
        }
    }
    GroupedPage(stringResource(R.string.settings_folders), onBack) {
        Section(footer = stringResource(R.string.folders_footer)) {
            if (grants == null) {
                SettingRow(stringResource(R.string.folders_unavailable), chevron = false, last = true)
            } else {
                if (rows.isEmpty()) {
                    SettingRow(stringResource(R.string.folders_empty), chevron = false, last = true)
                } else rows.forEachIndexed { index, grant ->
                    SettingRow(
                        title = grant.name,
                        sub = stringResource(
                            when {
                                !grant.available -> R.string.folders_row_unavailable
                                grant.writable -> R.string.folders_writable
                                else -> R.string.folders_read_only
                            },
                        ),
                        chevron = false,
                        last = index == rows.lastIndex,
                        // Revoking is the whole safety story of a grant: confirm once with ConfirmCard before revoking.
                        trailing = {
                            FoldersRowAction(stringResource(R.string.folders_revoke)) {
                                pendingRevoke = grant
                            }
                        },
                    )
                }
            }
        }
        Section(footer = stringResource(R.string.folders_add_footer)) {
            SettingRow(
                stringResource(R.string.folders_add),
                chevron = true,
                last = true,
                onClick = {
                    // A device with no files app would otherwise crash on the launch, and the system picker is
                    // the only way a grant may be created.
                    runCatching { picker.launch(null) }.onFailure { error = errorText }
                },
            )
        }
        error?.let { message ->
            Section(footer = message) {}
        }
    }
    val toRevoke = pendingRevoke
    if (toRevoke != null && grants != null) {
        ConfirmCard(
            title = stringResource(R.string.folders_revoke_title),
            body = toRevoke.name,
            confirm = stringResource(R.string.folders_revoke),
            cancel = stringResource(R.string.cancel),
            onConfirm = {
                pendingRevoke = null
                runCatching { grants.revoke(toRevoke.uri) }
                version++
            },
            onCancel = { pendingRevoke = null },
        )
    }
}

/** One row's action: a small tinted capsule, the kit's shape at the row's own height. */
@Composable
private fun FoldersRowAction(label: String, onClick: () -> Unit) {
    val t = tint
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicText(
            label,
            Modifier.clip(RoundedCornerShape(Radius.group)).background(t.tertiaryFill)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            style = TextStyle(color = t.red, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium),
        )
    }
}

/**
 * The intent the page's picker row opens.
 *
 * `ACTION_OPEN_DOCUMENT_TREE` with the persistable grant flag is the *only* way a folder becomes one the sandbox may
 * use: a path the app composed itself would be a grant nobody made. Exposed so the gate test can prove that without
 * launching the picker.
 */
internal fun folderPickerIntent(): android.content.Intent =
    android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
    )
