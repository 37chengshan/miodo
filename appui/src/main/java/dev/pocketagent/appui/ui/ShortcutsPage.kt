package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.mascot.MascotState

/*
 * AUDIT-G: Settings → 快捷句. How many rows the home page shows, how many pills a row, which pills and in what
 * order, whether the phone may recommend them from use, and the way back to the built-in list.
 *
 * Rows use the same kit as every other settings page ([GroupedPage], [Section], [SettingRow]). The list is the
 * one place that does not: a row per pill, with the pill itself as a brand-coloured chip so the owner sees what
 * they are ordering, a switch, and — because a drag is not a thing TalkBack can do — the same two moves as
 * buttons, which is how the gate tests order.
 */

@Composable
internal fun ShortcutsPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val store = remember { ShortcutStore(ctx.applicationContext) }
    val prefs = remember { ShortcutPrefs(ctx.applicationContext) }
    val zh = remember { ctx.resources.configuration.locales[0].language.startsWith("zh") }
    val examples = remember(zh) { shortcuts(if (zh) "zh" else "en") }
    val apps = remember { knownApps }
    // Everything there is, edits and the owner's own included, before use reorders it (AUDIT-G).
    var listVersion by remember { mutableIntStateOf(0) }
    val all = remember(zh, listVersion) { store.pills(examples, apps) }
    var rows by remember { mutableIntStateOf(prefs.rows) }
    var perRow by remember { mutableIntStateOf(prefs.perRow) }
    var suggest by remember { mutableStateOf(prefs.autoSuggest) }
    var order by remember { mutableStateOf(prefs.order) }
    var hidden by remember { mutableStateOf(prefs.hidden) }
    var askingReset by remember { mutableStateOf(false) }
    // A list the owner never arranged starts from the built-in order.
    // Every pill, hidden ones included (see [pageList]): this is where a switched-off one comes back.
    val arranged = remember(order, all) { pageList(all, order, hidden, autoSuggest = false) }
    val backdrop = rememberLayerBackdrop()
    // Which pill the editor is open on, and the key it replaces (null = a new one).
    var editing by remember { mutableStateOf<Pair<Shortcut, String?>?>(null) }

    GroupedPage(stringResource(R.string.settings_shortcuts), onBack) {
        Section(header = stringResource(R.string.shortcuts_rows), footer = stringResource(R.string.shortcuts_rows_footer)) {
            StepRow(stringResource(R.string.shortcuts_rows_count), rows, ShortcutPrefs.MIN_ROWS, ShortcutPrefs.MAX_ROWS,
                last = false,
                onChange = { rows = it; prefs.rows = it; if (perRow > 0) { perRow = 0; prefs.perRow = 0 } })
            val auto = stringResource(R.string.shortcuts_per_row_auto)
            StepRow(stringResource(R.string.shortcuts_per_row), perRow, 0, ShortcutPrefs.maxPerRow,
                last = true,
                label = { if (it == 0) auto else it.toString() },
                onChange = { perRow = it; prefs.perRow = it })
        }

        Section(header = stringResource(R.string.shortcuts_suggest), footer = stringResource(R.string.shortcuts_suggest_footer)) {
            SettingRow(stringResource(R.string.shortcuts_auto_suggest), sub = stringResource(R.string.shortcuts_auto_suggest_why),
                last = true, chevron = false, trailing = { SwitchDot(on = suggest) },
                onClick = { suggest = !suggest; prefs.autoSuggest = suggest })
        }

        // The list: one row a pill, a switch, and the two moves as buttons (a drag is not something TalkBack can do).
        Section(header = stringResource(R.string.shortcuts_list), footer = stringResource(R.string.shortcuts_list_footer)) {
            if (arranged.isEmpty()) {
                SettingRow(stringResource(R.string.shortcuts_empty), last = true, chevron = false)
            } else arranged.forEachIndexed { i, s ->
                ShortcutSettingRow(
                    s = s, on = s.key !in hidden, first = i == 0, last = i == arranged.lastIndex,
                    onToggle = {
                        val next = if (s.key in hidden) hidden - s.key else hidden + s.key
                        hidden = next; prefs.hidden = next
                    },
                    onUp = { val o = moveShortcut(effectiveOrder(order, all), s.key, -1); order = o; prefs.order = o },
                    onDown = { val o = moveShortcut(effectiveOrder(order, all), s.key, +1); order = o; prefs.order = o },
                    onEdit = { editing = s to s.key },
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        MainButton(stringResource(R.string.shortcuts_add), icon = Glyph.Plus) { editing = newShortcutDraft(examples) to null }

        Section(footer = stringResource(R.string.shortcuts_reset_footer)) {
            SettingRow(stringResource(R.string.shortcuts_reset), last = true, chevron = false, titleColor = t.red,
                onClick = { askingReset = true })
        }
        if (askingReset) ConfirmCard(
            title = stringResource(R.string.shortcuts_reset_title),
            body = stringResource(R.string.shortcuts_reset_body),
            confirm = stringResource(R.string.shortcuts_reset_confirm),
            cancel = stringResource(R.string.cancel),
            onConfirm = {
                askingReset = false
                prefs.reset()
                rows = prefs.rows; perRow = prefs.perRow; suggest = prefs.autoSuggest; order = prefs.order; hidden = prefs.hidden
            },
            onCancel = { askingReset = false },
        )
    }
    editing?.let { (s, key) ->
        ShortcutEditor(s, (all + apps).distinctBy { it.pkg }, zh, backdrop,
            onSave = { sentence, pkg ->
                // A new pill is inserted at the front of the owner's order so it is visible at once.
                if (key == null) {
                    val k = ShortcutStore.normalize(sentence)
                    if (k.isNotEmpty() && k !in effectiveOrder(order, all)) prefs.order = listOf(k) + effectiveOrder(order, all)
                    store.edit(k, sentence, pkg)
                    order = prefs.order; hidden = prefs.hidden
                } else store.edit(key, sentence, pkg)
                listVersion++
            },
            onClose = { editing = null })
    }
}

/**
 * What the settings list shows: **every** pill in the owner's order, hidden ones included — this page is the only
 * place a switched-off pill can be switched back on, so filtering here would make "off" permanent. The home page
 * is where [ShortcutPrefs.hidden] applies.
 */
internal fun pageList(all: List<Shortcut>, order: List<String>, hidden: Set<String>, autoSuggest: Boolean): List<Shortcut> =
    arrangeShortcuts(all, effectiveOrder(order, all), emptySet(), autoSuggest, emptyList())

/** The order the moves work on: the owner's, or the built-in one when they never arranged it. */
internal fun effectiveOrder(order: List<String>, all: List<Shortcut>): List<String> =
    if (order.isEmpty()) defaultOrder(all) else order + all.map { it.key }.filter { it !in order }

/** A blank pill for "add": the picker starts on no app, and Save asks for a sentence. */
internal fun newShortcutDraft(all: List<Shortcut>): Shortcut =
    Shortcut("", "", "", "", all.firstOrNull()?.brand ?: 0xFF0177FD, key = "custom:" + android.os.SystemClock.elapsedRealtime())

/** A `–  3  +` stepper as a settings row: the same height and hairline as every other row. */
@Composable
private fun StepRow(
    title: String, value: Int, min: Int, max: Int, last: Boolean,
    label: (Int) -> String = { it.toString() },
    onChange: (Int) -> Unit,
) {
    val t = tint
    SettingRow(title, last = last, chevron = false, trailing = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            StepButton(if (value > min) t.label else t.tertiaryLabel, R.string.cd_minus) { if (value > min) onChange(value - 1) }
            BasicText(label(value), Modifier.widthIn(min = 56.dp), maxLines = 1,
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body, textAlign = TextAlign.Center))
            StepButton(if (value < max) t.label else t.tertiaryLabel, R.string.cd_plus) { if (value < max) onChange(value + 1) }
        }
    })
}

@Composable
private fun StepButton(colour: androidx.compose.ui.graphics.Color, label: Int, onClick: () -> Unit) {
    val text = stringResource(label)
    Box(Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = text }, contentAlignment = Alignment.Center) {
        // A glyph, not a character: the same weight as the rest of the kit.
        if (label == R.string.cd_minus) GlyphIcon(Glyph.Minus, colour, size = IconSize.small, weight = IconStroke.bold)
        else GlyphIcon(Glyph.Plus, colour, size = IconSize.small, weight = IconStroke.bold)
    }
}

/**
 * One pill in the list. The chip is the pill's own brand card, so the order on this page matches the order on
 * the home page; [onUp]/[onDown] are the moves a drag would make, reachable by TalkBack.
 */
@Composable
private fun ShortcutSettingRow(
    s: Shortcut, on: Boolean, first: Boolean, last: Boolean,
    onToggle: () -> Unit, onUp: () -> Unit, onDown: () -> Unit, onEdit: () -> Unit,
) {
    val t = tint
    val pillShape = RoundedCornerShape(50)
    val brandColor = Color(s.brand)
    val editCd = stringResource(R.string.cd_edit)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = Space.l, end = Space.m, top = Space.s, bottom = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            SwitchDot(on = on, onClickLabel = stringResource(if (on) R.string.cd_turn_off else R.string.cd_turn_on), onClick = onToggle)
            Box(Modifier.weight(1f)) {
                Row(
                    Modifier
                        .testTag("shortcut_pill_${s.key}")
                        .height(34.dp)
                        .then(
                            if (t.dark) Modifier.clip(pillShape)
                                .background(brandColor.copy(alpha = .18f).compositeOver(t.tertiaryFill))
                                .border(1.dp, brandColor.copy(alpha = .32f), pillShape)
                            else Modifier.brandCard(brandColor, pillShape),
                        )
                        .clickable(role = Role.Button, onClickLabel = editCd, onClick = onEdit)
                        .padding(start = 10.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (s.pkg.isEmpty()) PocketPicture(MascotState.Idle, 18.dp) else AppIcon(s.pkg, s.app, s.brand, 18.dp)
                    BasicText(
                        listOf(s.app, s.action).filter { it.isNotEmpty() }.joinToString("  "),
                        modifier = Modifier.testTag("shortcut_pill_text_${s.key}"),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = TextStyle(color = t.label.copy(alpha = if (on) 1f else .45f), fontSize = IosType.subheadline),
                    )
                }
            }
            // Grouped reorder control (keeps accessible up/down actions while reducing row clutter; tapping the pill edits).
            Row(
                Modifier.clip(RoundedCornerShape(Radius.image)).background(t.tertiaryFill),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MoveButton(Glyph.ArrowUp, R.string.cd_move_up, enabled = !first, onClick = onUp)
                Box(Modifier.width(0.5.dp).height(16.dp).background(t.line))
                MoveButton(Glyph.ArrowDown, R.string.cd_move_down, enabled = !last, onClick = onDown)
            }
        }
        if (!last) Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

@Composable
private fun MoveButton(glyph: Glyph, label: Int, enabled: Boolean, onClick: () -> Unit) {
    val t = tint
    val text = stringResource(label)
    Box(Modifier.size(width = 32.dp, height = 34.dp)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = text },
        contentAlignment = Alignment.Center) {
        GlyphIcon(glyph, if (enabled) t.blueText else t.tertiaryLabel, size = IconSize.small, weight = IconStroke.regular)
    }
}
