package dev.pocketagent.appui.ui

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.agent.memory.MemoryPort
import dev.pocketagent.agent.memory.MemoryRuntime
import dev.pocketagent.appui.R
import dev.pocketagent.memory.MemoryEdit
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemoryStore
import kotlinx.coroutines.delay

/**
 * Memory management page inspired by Poki's `MemoryView.swift` & `MemoryParts.swift`,
 * backed by `:agent`'s [MemoryRuntime] / `:m0c-core`'s [MemoryStore].
 */
@Composable
fun MemoryPage(
    onBack: () -> Unit,
    store: MemoryStore? = null,
) {
    val t = tint
    val ctx = LocalContext.current
    val runtime: MemoryPort? = remember(ctx, store) { if (store == null) MemoryRuntime.of(ctx) else null }
    var version by remember { mutableIntStateOf(0) }

    val allItems: List<MemoryItem> = if (store != null) {
        remember(store, version) { store.all() }
    } else {
        val flowItems by runtime!!.items.collectAsState()
        flowItems
    }

    var query by remember { mutableStateOf("") }
    var newMemory by remember { mutableStateOf("") }
    var editingItem by remember { mutableStateOf<MemoryItem?>(null) }
    var editBuffer by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var deletedUndo by remember { mutableStateOf<MemoryItem?>(null) }

    LaunchedEffect(deletedUndo) {
        val current = deletedUndo ?: return@LaunchedEffect
        delay(5_000) // clock: 5s undo banner lifetime
        if (deletedUndo?.id == current.id) deletedUndo = null
    }

    val filtered = remember(allItems, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) allItems else allItems.filter {
            it.content.lowercase().contains(q) || (it.appPackage?.lowercase()?.contains(q) == true)
        }
    }

    val grouped = remember(filtered) {
        filtered.groupBy { it.appPackage }
            .entries
            .sortedWith(compareBy<Map.Entry<String?, List<MemoryItem>>> { it.key != null }.thenBy { it.key.orEmpty() })
    }

    val invalidError = stringResource(R.string.memory_sensitive_refused)
    val fullError = stringResource(R.string.memory_full_refused)

    fun performRemember(text: String, appPkg: String? = null) {
        val res = if (store != null) store.remember(text, text, MemoryKind.Fact, appPkg)
        else runtime!!.remember(text, text, appPkg)
        when (res) {
            is MemoryEdit.Stored -> {
                feedback = null
                version++
            }
            is MemoryEdit.RefusedSensitive -> feedback = invalidError
            MemoryEdit.RefusedFull -> feedback = fullError
            else -> Unit
        }
    }

    fun performDelete(item: MemoryItem) {
        val ok = if (store != null) store.remove(item.id) else runtime!!.remove(item.id)
        if (ok) {
            deletedUndo = item
            version++
        }
    }

    fun performPin(item: MemoryItem, pinned: Boolean) {
        val ok = if (store != null) store.setPinned(item.id, pinned) else runtime!!.setPinned(item.id, pinned)
        if (ok) version++
    }

    GroupedPage(
        title = stringResource(R.string.settings_memory),
        onBack = onBack,
        action = if (allItems.isNotEmpty()) {
            {
                BasicText(
                    stringResource(R.string.memory_clear_all),
                    Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { confirmClear = true }
                        .padding(horizontal = Space.m, vertical = Space.xs),
                    style = TextStyle(color = t.red, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium),
                )
            }
        } else null,
    ) {
        // Search & quick add
        Section(footer = stringResource(R.string.memory_footer)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                GlyphIcon(Glyph.Search, t.secondaryLabel, size = IconSize.medium)
                SoftField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f),
                    hint = stringResource(R.string.memory_search_hint),
                    textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                )
                if (query.isNotEmpty()) {
                    GlyphIcon(
                        Glyph.Cross,
                        t.secondaryLabel,
                        Modifier.clickable(role = Role.Button) { query = "" }.padding(4.dp),
                        size = IconSize.small,
                    )
                }
            }
            Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                SoftField(
                    value = newMemory,
                    onValueChange = { newMemory = it },
                    modifier = Modifier.weight(1f),
                    hint = stringResource(R.string.memory_add_hint),
                    textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                )
                val canAdd = newMemory.isNotBlank()
                Box(
                    Modifier
                        .clip(CircleShape)
                        .background(if (canAdd) t.blue else t.tertiaryFill)
                        .clickable(enabled = canAdd, role = Role.Button) {
                            val text = newMemory.trim()
                            newMemory = ""
                            performRemember(text)
                        }
                        .padding(horizontal = Space.m, vertical = 6.dp),
                ) {
                    BasicText(
                        stringResource(R.string.memory_add_action),
                        style = TextStyle(color = if (canAdd) Color.White else t.secondaryLabel, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }

        feedback?.let { msg ->
            Section(footer = msg) {}
        }

        deletedUndo?.let { item ->
            Spacer(Modifier.height(Space.m))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.group))
                    .background(t.card)
                    .padding(horizontal = Space.l, vertical = Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(R.string.memory_deleted_banner, item.content),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.label, fontSize = IosType.footnote),
                )
                Spacer(Modifier.width(Space.m))
                BasicText(
                    stringResource(R.string.memory_undo),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) {
                            deletedUndo = null
                            performRemember(item.content, item.appPackage)
                            if (item.pinned) {
                                val target = (if (store != null) store.all() else runtime!!.items.value)
                                    .firstOrNull { it.content == item.content }
                                if (target != null) performPin(target, true)
                            }
                        }
                        .padding(horizontal = Space.s, vertical = 4.dp),
                    style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
                )
            }
        }

        if (grouped.isEmpty()) {
            Section {
                SettingRow(
                    title = stringResource(if (query.isBlank()) R.string.memory_empty else R.string.memory_search_empty),
                    chevron = false,
                    last = true,
                )
            }
        } else {
            grouped.forEach { (pkg, groupItems) ->
                val header = if (pkg == null) stringResource(R.string.memory_about_you) else resolveAppName(ctx, pkg)
                Section(header = header) {
                    groupItems.forEachIndexed { index, item ->
                        MemoryItemRow(
                            item = item,
                            last = index == groupItems.lastIndex,
                            onTogglePin = { performPin(item, !item.pinned) },
                            onEdit = {
                                editingItem = item
                                editBuffer = item.content
                            },
                            onDelete = { performDelete(item) },
                        )
                    }
                }
            }
        }
    }

    val toEdit = editingItem
    if (toEdit != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { editingItem = null }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.card))
                    .background(t.card)
                    .padding(Space.xl),
                verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                BasicText(
                    stringResource(R.string.memory_edit_title),
                    style = TextStyle(color = t.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.row))
                        .background(t.page)
                        .padding(Space.m),
                ) {
                    SoftField(
                        value = editBuffer,
                        onValueChange = { editBuffer = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                        maxLines = 4,
                        textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp)
                            .clip(CircleShape)
                            .background(t.tertiaryFill)
                            .clickable(role = Role.Button) { editingItem = null },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(stringResource(R.string.cancel), style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp)
                            .clip(CircleShape)
                            .background(t.blue)
                            .clickable(role = Role.Button) {
                                val nextText = editBuffer.trim()
                                editingItem = null
                                if (nextText.isNotEmpty() && nextText != toEdit.content) {
                                    if (store != null) store.remove(toEdit.id) else runtime!!.remove(toEdit.id)
                                    performRemember(nextText, toEdit.appPackage)
                                    if (toEdit.pinned) {
                                        val refreshed = (if (store != null) store.all() else runtime!!.items.value)
                                            .firstOrNull { it.content == nextText }
                                        if (refreshed != null) performPin(refreshed, true)
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(stringResource(R.string.save), style = TextStyle(color = Color.White, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                    }
                }
            }
        }
    }

    if (confirmClear) {
        ConfirmCard(
            title = stringResource(R.string.memory_clear_title),
            body = stringResource(R.string.memory_clear_body),
            confirm = stringResource(R.string.memory_clear_confirm),
            cancel = stringResource(R.string.cancel),
            onConfirm = {
                confirmClear = false
                if (store != null) store.clearAll() else runtime!!.clearAll()
                deletedUndo = null
                version++
            },
            onCancel = { confirmClear = false },
        )
    }
}

@Composable
private fun MemoryItemRow(
    item: MemoryItem,
    last: Boolean,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val t = tint
    val pinLabel = stringResource(if (item.pinned) R.string.memory_unpin else R.string.memory_pin)
    val delLabel = stringResource(R.string.delete)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onEdit)
                .padding(start = Space.l, end = Space.m, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    item.content,
                    style = TextStyle(color = t.label, fontSize = IosType.body),
                )
                if (item.pinned) {
                    BasicText(
                        stringResource(R.string.memory_pinned_badge),
                        style = TextStyle(color = t.blueText, fontSize = IosType.caption, fontWeight = FontWeight.Medium),
                    )
                }
            }
            Spacer(Modifier.width(Space.s))
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(if (item.pinned) t.blueSoft else t.tertiaryFill)
                    .clickable(role = Role.Button, onClick = onTogglePin)
                    .semantics { contentDescription = pinLabel },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(Glyph.Lock, if (item.pinned) t.blueText else t.secondaryLabel, size = IconSize.small)
            }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(t.tertiaryFill)
                    .clickable(role = Role.Button, onClick = onDelete)
                    .semantics { contentDescription = delLabel },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(Glyph.Cross, t.red, size = IconSize.small)
            }
        }
        if (!last) Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

private fun resolveAppName(context: Context, pkg: String): String = try {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (_: PackageManager.NameNotFoundException) {
    pkg
}
