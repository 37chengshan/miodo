package dev.pocketagent.appui.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.focusRequester
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.mascot.MascotState
import kotlinx.coroutines.launch

/*
 * Settings (merged spec #14, #16, #18; M1 keeps the minimum): who it is, what the phone allows,
 * the model and key, how sending is approved (read-only: every send asks), about.
 * Full screen on a phone; pages inside slide in from the end and back out.
 */

/** The real planner; settings and the key are read from their stores at the moment it plans. */
class PrefsPlanner(context: Context) : dev.pocketagent.agent.Planner {
    private val app = context.applicationContext

    /**
     * M10b: the names the planner may answer identity questions with. Read on every plan from the same store the
     * naming card writes, so "What is your name?" is answered rather than turned into a settings get. Only the
     * two already-validated strings leave the store; nothing else is exposed to the prompt.
     */
    private val names = {
        val prefs = app.getSharedPreferences(
            dev.pocketagent.appui.settings.SettingsKeys.NAMES, Context.MODE_PRIVATE,
        )
        prefs.getString(dev.pocketagent.appui.settings.SettingsKeys.NAMES_AGENT, "").orEmpty().takeIf { it.isNotBlank() } to
            prefs.getString(dev.pocketagent.appui.settings.SettingsKeys.NAMES_USER, "").orEmpty().takeIf { it.isNotBlank() }
    }

    override fun plan(userText: String, context: dev.pocketagent.agent.PlanContext) =
        dev.pocketagent.agent.LlmPlanner(app, names = names).plan(userText, context)
}

private enum class SettingsPage { Main, Names, Model, Voice, Call, Shortcuts, Appearance, Approval, Setup, About, RunMode, Pairing, Live, Schedules, Care, Folders }

@Composable
fun SettingsScreen(onClose: () -> Unit, onWelcome: () -> Unit, startAtModel: Boolean = false, startAtPairing: Boolean = false, startAt: String? = null) {
    // startAt: a page a sentence asked for (M04 wire names); back from it closes, like the model/pairing deep links.
    val asked = when (startAt) {
        "model" -> SettingsPage.Model; "voice" -> SettingsPage.Voice; "pairing" -> SettingsPage.Pairing
        "approval" -> SettingsPage.Approval; "appearance" -> SettingsPage.Appearance; "schedules" -> SettingsPage.Schedules
        "shortcuts" -> SettingsPage.Shortcuts; "live" -> SettingsPage.Live
        "care" -> SettingsPage.Care; "runmode" -> SettingsPage.RunMode; "folders" -> SettingsPage.Folders
        "setup" -> SettingsPage.Setup; else -> null
    }
    val start = asked ?: if (startAtModel) SettingsPage.Model else if (startAtPairing) SettingsPage.Pairing else SettingsPage.Main
    // A real stack (tt 11-23): Setup → Model and back lands on Setup again, not on the main list. Opened straight at a
    // page (welcome, the notice, a sentence), that page is the root and back from it closes settings.
    val stack = remember { androidx.compose.runtime.mutableStateListOf(start) }
    var pushing by remember { mutableStateOf(true) }
    // The main list keeps its scroll while a sub-page is open over it; a popped page forgets its own.
    val states = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val go = { p: SettingsPage -> if (stack.last() != p) { pushing = true; stack.add(p) } }
    val pop = { if (stack.size > 1) { pushing = false; states.removeState(stack.removeAt(stack.lastIndex).name) } else onClose() }
    PushContent(stack.last(), forward = pushing, label = "settings") { p ->
        val back = pop
        states.SaveableStateProvider(p.name) { when (p) {
            SettingsPage.Main -> MainSettings(onClose, go, onWelcome)
            SettingsPage.Names -> NamesPage(back)
            SettingsPage.Model -> ModelPage(back)
            SettingsPage.Voice -> VoicePage(back)
            SettingsPage.Call -> CallSettingsPage(back)
            // AUDIT-G: what the home page shows, and in what order. The editor is the home page's own card, so the
            // page hands the edit back up rather than growing a second way to write a shortcut.
            SettingsPage.Shortcuts -> ShortcutsPage(back)
            SettingsPage.Appearance -> AppearancePage(back)
            SettingsPage.Approval -> ApprovalPage(back)
            SettingsPage.Setup -> SetupPage(back, openModel = { go(SettingsPage.Model) }, openPairing = { go(SettingsPage.Pairing) })
            SettingsPage.About -> AboutPage(back)
            SettingsPage.RunMode -> RunModePage(back)
            SettingsPage.Pairing -> PairingPage(back)
            SettingsPage.Live -> LiveViewPage(back)
            SettingsPage.Care -> CarePage(back)
            // F8-FILE: the granted folders. Its own page under Setup rather than a new top-level entry: a folder is
            // part of "what this assistant may touch", which is the section the page lives in.
            SettingsPage.Folders -> FoldersPage(back)
            SettingsPage.Schedules -> SchedulesPage(dev.pocketagent.appui.SessionHolder.session?.scheduled, back)
        } }
    }
}

@Composable
private fun MainSettings(onClose: () -> Unit, go: (SettingsPage) -> Unit, onWelcome: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val names = LocalNames.current
    val missing = rememberMissing()
    val llm = remember { ModelPrefs(ctx) }
    val voiceMode = remember { VoicePrefs(ctx).settings.mode }
    val callVoice = remember { CallPrefs(ctx) }.voice.id
    val shortcutRows = remember { ShortcutPrefs(ctx) }.rows
    val mode = remember { AppearancePrefs(ctx) }.mode
    val handsOff = remember { dev.pocketagent.m0c.HandsOffPref.get(ctx) }
    val runMode = remember { RunModePref.get(ctx) }
    val link = VdLink.port?.state?.collectAsState()?.value
    // Guarantee the top readiness card stays strictly honest with the live model & pairing rows shown below it.
    val requiredMissing = remember(missing, llm.hasKey, link) {
        buildList {
            addAll(missing.filter { it in checklist && it !in optionalNeeds })
            if (!llm.hasKey && Need.Model !in this) add(Need.Model)
            if (link !is dev.pocketagent.m0c.display.DebugConnectionState.Ready && Need.Pairing !in this) add(Need.Pairing)
        }.sortedBy { checklist.indexOf(it) }
    }
    LaunchedEffect(Unit) { LiveFpsPref.load(ctx) }
    val fps by LiveFpsPref.current.collectAsState()
    val folders = remember { dev.pocketagent.appui.folders.FolderHolder.grants }
    val folderCount = remember(folders) { runCatching { folders?.grants()?.size ?: 0 }.getOrDefault(0) }

    GroupedPage(stringResource(R.string.settings), onClose) {
        // Who it is: the picture, its name and what it calls you; tap to change.
        Section {
            SettingRow(
                agentName(),
                sub = if (names.user.isNotBlank()) stringResource(R.string.settings_calls_you, names.user) else stringResource(R.string.settings_names_hint),
                last = true,
                leading = { Box(Modifier.size(44.dp).clip(CircleShape).background(t.portrait), contentAlignment = Alignment.Center) { PocketPicture(MascotState.Idle, 44.dp) } },
                onClick = { go(SettingsPage.Names) },
            )
        }

        // Top readiness summary card: green "All set" or amber "N items left" with one-tap jump to fix the first blocker.
        val firstBlocker = requiredMissing.firstOrNull()
        val fixFirst: () -> Unit = {
            when (firstBlocker) {
                Need.Model -> go(SettingsPage.Model)
                Need.Pairing -> go(SettingsPage.Pairing)
                else -> go(SettingsPage.Setup)
            }
        }
        Section {
            SettingRow(
                title = stringResource(R.string.setup_title),
                sub = if (requiredMissing.isEmpty()) stringResource(R.string.settings_all_set) else stringResource(R.string.settings_missing, requiredMissing.size),
                leading = { StatusMark(ok = requiredMissing.isEmpty()) },
                trailing = if (requiredMissing.isNotEmpty()) {
                    {
                        dev.pocketagent.appui.ui.kit.MiodoPill(
                            text = stringResource(R.string.settings_status_fix),
                            ink = t.amberInk,
                            ground = t.amberSoft,
                        )
                    }
                } else null,
                chevron = requiredMissing.isEmpty(),
                last = true,
                onClick = if (requiredMissing.isEmpty()) ({ go(SettingsPage.Setup) }) else fixFirst,
            )
        }

        // Model & Capabilities: model sits first as the engine behind all device capabilities (eliminates orphan 1-row section).
        Section(stringResource(R.string.settings_section_capabilities)) {
            SettingRow(
                stringResource(R.string.settings_model),
                icon = Glyph.Key,
                iconTone = if (llm.hasKey) IconTone.Blue else IconTone.Amber,
                value = if (llm.hasKey) llm.model else stringResource(R.string.settings_no_key),
                valueColor = if (llm.hasKey) null else t.amberInk,
                valueYields = llm.hasKey,
                onClick = { go(SettingsPage.Model) },
            )
            SettingRow(stringResource(R.string.run_mode), icon = Glyph.Screen, value = stringResource(runModeName(runMode)), onClick = { go(SettingsPage.RunMode) })
            SettingRow(
                stringResource(R.string.pair_title),
                icon = Glyph.Link,
                iconTone = if (link is dev.pocketagent.m0c.display.DebugConnectionState.Ready) IconTone.Blue else IconTone.Amber,
                value = pairingStateText(link),
                valueColor = if (link is dev.pocketagent.m0c.display.DebugConnectionState.Ready) t.green else t.amberInk,
                onClick = { go(SettingsPage.Pairing) },
            )
            SettingRow(stringResource(R.string.live_view), icon = Glyph.Photo, value = stringResource(R.string.live_fps_value, fps), onClick = { go(SettingsPage.Live) })
            SettingRow(stringResource(R.string.care_title), icon = Glyph.Bolt, onClick = { go(SettingsPage.Care) })
            SettingRow(
                stringResource(R.string.settings_folders),
                icon = Glyph.Document,
                value = if (folderCount == 0) stringResource(R.string.folders_none) else folderCount.toString(),
                last = true,
                onClick = { go(SettingsPage.Folders) },
            )
        }

        // Preferences: voice input, voice call, shortcuts, appearance, send approval.
        Section(stringResource(R.string.settings_section_preferences)) {
            SettingRow(stringResource(R.string.settings_voice), icon = Glyph.Mic, value = voiceModeName(voiceMode), onClick = { go(SettingsPage.Voice) })
            SettingRow(
                stringResource(R.string.settings_call),
                icon = Glyph.Phone,
                value = stringResource(if (callVoice == CallVoice.Tide.id) R.string.call_voice_tide else R.string.call_voice_stella),
                onClick = { go(SettingsPage.Call) },
            )
            SettingRow(stringResource(R.string.settings_shortcuts), icon = Glyph.Pencil, value = stringResource(R.string.shortcuts_rows_value, shortcutRows), onClick = { go(SettingsPage.Shortcuts) })
            SettingRow(
                stringResource(R.string.call_settings_appearance),
                icon = Glyph.Palette,
                value = stringResource(
                    when (mode) {
                        ThemeMode.System -> R.string.look_follow_system
                        ThemeMode.Light -> R.string.look_light
                        ThemeMode.Dark -> R.string.look_dark
                    }
                ),
                onClick = { go(SettingsPage.Appearance) },
            )
            SettingRow(
                stringResource(R.string.settings_approval),
                icon = Glyph.Lock,
                value = stringResource(if (handsOff) R.string.approval_hands_off else R.string.approval_every),
                last = true,
                onClick = { go(SettingsPage.Approval) },
            )
        }

        // About
        Section(stringResource(R.string.settings_section_about)) {
            SettingRow(stringResource(R.string.settings_welcome_again), icon = Glyph.Retry, iconTone = IconTone.Gray, onClick = onWelcome)
            SettingRow(stringResource(R.string.settings_about), icon = Glyph.Info, iconTone = IconTone.Gray, last = true, onClick = { go(SettingsPage.About) })
        }
    }
}

/** A plain field in a card row: label on top, the text under it, an optional control at its right. */
@Composable
internal fun FieldRow(label: String, value: String, onChange: (String) -> Unit, hint: String = "", secret: Boolean = false, last: Boolean = false, keyboard: KeyboardType = KeyboardType.Text, trailing: (@Composable () -> Unit)? = null) {
    val t = tint
    val field = remember { androidx.compose.ui.focus.FocusRequester() }
    val ime = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    // AUDIT C6: the whole row (label, padding, empty hint) focuses the field, not only the text line.
    // A gesture, not a clickable, so TalkBack still sees one node; the trailing control takes its own taps.
    // Focus answers the tap (tt 2026-11-18): the label turns blue and a blue line draws itself under the row.
    var focused by remember { mutableStateOf(false) }
    val labelInk by androidx.compose.animation.animateColorAsState(if (focused) t.blue else t.secondaryLabel, Physics.quick(), label = "label")
    val under by androidx.compose.animation.core.animateFloatAsState(if (focused) 1f else 0f, Physics.press(), label = "under")
    Column(Modifier.fillMaxWidth()
        .pointerInput(Unit) { detectTapGestures { runCatching { field.requestFocus() }; ime?.show() } }
        .padding(start = 16.dp, end = 16.dp, top = 10.dp)) {
        BasicText(label, style = TextStyle(color = labelInk, fontSize = IosType.footnote))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SoftField(value, onChange, Modifier.fillMaxWidth().focusRequester(field).semantics { contentDescription = label },
                    hint = hint, textStyle = TextStyle(color = t.label, fontSize = IosType.body), secret = secret, onFocus = { focused = it },
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Next, autoCorrectEnabled = false))
            }
            if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
        }
        Box(Modifier.fillMaxWidth().height(1.dp)) {
            if (!last) Box(Modifier.fillMaxWidth().height(0.5.dp).background(t.line))
            Box(Modifier.fillMaxWidth().height(1.dp).graphicsLayer { scaleX = under; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, .5f); alpha = under }.background(t.blue))
        }
    }
}

@Composable
private fun NamesPage(onBack: () -> Unit) {
    val names = LocalNames.current
    var agent by remember { mutableStateOf(names.agent) }
    var user by remember { mutableStateOf(names.user) }
    GroupedPage(stringResource(R.string.names_title), onBack) {
        Section(footer = stringResource(R.string.names_footer)) {
            FieldRow(stringResource(R.string.names_agent), agent, { agent = it.take(MAX_NAME) }, hint = dev.pocketagent.appui.mascot.MascotLook.character.name)
            FieldRow(stringResource(R.string.names_user), user, { user = it.take(MAX_NAME) }, hint = stringResource(R.string.names_user_hint), last = true)
        }
        Spacer(Modifier.height(24.dp))
        MainButton(stringResource(R.string.save)) { names.save(agent, user); onBack() }
    }
}

@Composable
private fun ApprovalPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    // 完全放手 (tt 2026-11-19): the engine approves for the owner; every check still runs. Read live by the engine.
    var handsOff by remember { mutableStateOf(dev.pocketagent.m0c.HandsOffPref.get(ctx)) }
    fun pick(on: Boolean) { handsOff = on; dev.pocketagent.m0c.HandsOffPref.set(ctx, on) }
    GroupedPage(stringResource(R.string.settings_approval), onBack) {
        Section(footer = stringResource(if (handsOff) R.string.approval_footer_hands_off else R.string.approval_footer)) {
            SettingRow(stringResource(R.string.approval_every), sub = stringResource(R.string.approval_every_sub), chevron = false,
                trailing = { if (!handsOff) GlyphIcon(Glyph.Check, tint.blue, size = 18.dp, weight = 2.2.dp) }, onClick = { pick(false) })
            SettingRow(stringResource(R.string.approval_hands_off), sub = stringResource(R.string.approval_hands_off_sub), chevron = false, last = true,
                trailing = { if (handsOff) GlyphIcon(Glyph.Check, tint.blue, size = 18.dp, weight = 2.2.dp) }, onClick = { pick(true) })
        }
        // How the owner confirms only matters while they are asked to.
        if (!handsOff) Section {
            SettingRow(stringResource(R.string.approval_unlock), value = stringResource(R.string.approval_unlock_value), chevron = false, last = true)
        }
    }
}

@Composable
private fun AboutPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty() }
    GroupedPage(stringResource(R.string.settings_about), onBack) {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PocketPicture(MascotState.Wave, 96.dp)
            Spacer(Modifier.height(10.dp))
            BasicText(stringResource(R.string.app_name), style = TextStyle(color = t.label, fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
            BasicText(version, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        }
        Section(footer = stringResource(R.string.about_port)) {
            SettingRow(stringResource(R.string.about_license), value = "AGPL-3.0", chevron = false, last = true)
        }
        Section(stringResource(R.string.about_oss)) {
            SettingRow("Kyant0/AndroidLiquidGlass", value = "Apache-2.0", chevron = false)
            SettingRow("AndroidX CameraX", value = "Apache-2.0", chevron = false)
            SettingRow("Jetpack Compose", value = "Apache-2.0", chevron = false, last = true)
        }
    }
}
