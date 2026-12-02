package dev.pocketagent.appui.ui

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.focusRequester
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Settings (merged spec #14, #16, #18; M1 keeps the minimum): who it is, what the phone allows,
 * the model and key, how sending is approved (read-only: every send asks), about.
 * Full screen on a phone; pages inside slide in from the end and back out.
 */

/** The real planner; settings and the key are read from their stores at the moment it plans. */
class PrefsPlanner(context: Context) : dev.pocketagent.agent.Planner {
    override val bypassForSingleEntryMika: Boolean = true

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
        dev.pocketagent.agent.LlmPlanner(
            app,
            names = names,
            // M9: a planning call costs a token block like any other, and until now nothing wrote it down — the book
            // file existed only for the two engine paths, so a chat run left no record at all. The address comes from
            // the same snapshot the request is built from, and the instance from the process's one book.
            usage = { who, usage ->
                dev.pocketagent.agent.usage.UsageBook.forApp(app).record(who, usage)
            },
            usageSource = {
                val bound = dev.pocketagent.model.ModelSnapshots.forApp(app)
                    .snapshot().main as? dev.pocketagent.model.RoleBinding.Ready
                dev.pocketagent.agent.usage.UsageWho(
                    // A chat send is not a task: it has no run id, and the book keys a run only when one exists.
                    runId = dev.pocketagent.agent.usage.UsageScope.currentRunId(),
                    accountId = bound?.accountId.orEmpty(),
                    providerId = bound?.providerId.orEmpty(),
                    model = bound?.modelId.orEmpty(),
                )
            },
        ).plan(userText, context)
}

private enum class SettingsPage { Main, Names, Model, Voice, Call, Shortcuts, Appearance, Approval, Setup, About, RunMode, Pairing, Live, Schedules, Care, Folders, Memory, Routines, Backup }

@Composable
fun SettingsScreen(onClose: () -> Unit, onWelcome: () -> Unit, startAtModel: Boolean = false, startAtPairing: Boolean = false, startAt: String? = null) {
    // startAt: a page a sentence asked for (M04 wire names); back from it closes, like the model/pairing deep links.
    val asked = when (startAt) {
        "model" -> SettingsPage.Model; "voice" -> SettingsPage.Voice; "pairing" -> SettingsPage.Pairing
        "approval" -> SettingsPage.Approval; "appearance" -> SettingsPage.Appearance; "schedules" -> SettingsPage.Schedules
        "shortcuts" -> SettingsPage.Shortcuts; "live" -> SettingsPage.Live
        "care" -> SettingsPage.Care; "runmode" -> SettingsPage.RunMode; "folders" -> SettingsPage.Folders
        "memory" -> SettingsPage.Memory; "routines" -> SettingsPage.Routines; "backup" -> SettingsPage.Backup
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
            SettingsPage.Model -> ModelSettingsPage(back)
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
            SettingsPage.Memory -> MemoryPage(back)
            SettingsPage.Routines -> RoutinesPage(back)
            SettingsPage.Backup -> BackupPage(back)
        } }
    }
}

@Composable
private fun MainSettings(onClose: () -> Unit, go: (SettingsPage) -> Unit, onWelcome: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val names = LocalNames.current
    val missing = rememberMissing()
    // One source with the model page and the planner (SMC-M): the roles and accounts, not the old single key.
    val models by rememberModelSettings().state.collectAsState()
    val modelReady = ModelHub.ready(models)
    val voiceMode = remember { VoicePrefs(ctx).settings.mode }
    val callVoice = remember { CallPrefs(ctx) }.voice.id
    val shortcutRows = remember { ShortcutPrefs(ctx) }.rows
    val mode = remember { AppearancePrefs(ctx) }.mode
    val handsOff = remember { dev.pocketagent.m0c.HandsOffPref.get(ctx) }
    val runMode = remember { RunModePref.get(ctx) }
    val link = VdLink.port?.state?.collectAsState()?.value
    // Guarantee the top readiness card stays strictly honest with the live model & pairing rows shown below it.
    val requiredMissing = remember(missing, modelReady, link) {
        buildList {
            addAll(missing.filter { it in checklist && it !in optionalNeeds })
            if (!modelReady && Need.Model !in this) add(Need.Model)
            if (link !is dev.pocketagent.m0c.display.DebugConnectionState.Ready && Need.Pairing !in this) add(Need.Pairing)
        }.sortedBy { checklist.indexOf(it) }
    }
    LaunchedEffect(Unit) { LiveFpsPref.load(ctx) }
    val fps by LiveFpsPref.current.collectAsState()
    val folders = remember { dev.pocketagent.appui.folders.FolderHolder.grants }
    var folderCount by remember(folders) { mutableIntStateOf(0) }
    LaunchedEffect(folders) {
        folderCount = withContext(Dispatchers.IO) { runCatching { folders?.grants()?.size ?: 0 }.getOrDefault(0) }
    }

    GroupedPage(stringResource(R.string.settings), onClose) {
        // Figma A (tt 11-28): one status card — who it is, whether it can work, and today's numbers — then the groups.
        val firstBlocker = requiredMissing.firstOrNull()
        val fixFirst: () -> Unit = {
            when (firstBlocker) {
                Need.Model -> go(SettingsPage.Model)
                Need.Pairing -> go(SettingsPage.Pairing)
                else -> go(SettingsPage.Setup)
            }
        }
        val paired = link is dev.pocketagent.m0c.display.DebugConnectionState.Ready
        // Motion fix: load usage file & secret-backed search status off the main thread so the first frame of
        // RisingSheet never stalls on disk/Keystore I/O.
        val ioScope = rememberCoroutineScope()
        var today by remember { mutableStateOf(0 to 0) }
        LaunchedEffect(Unit) {
            today = withContext(Dispatchers.IO) { todayNumbers(ctx) }
            while (true) {
                kotlinx.coroutines.delay(60_000) // clock: refresh cadence
                today = withContext(Dispatchers.IO) { todayNumbers(ctx) }
            }
        }
        val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(owner) {
            val watch = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    ioScope.launch { today = withContext(Dispatchers.IO) { todayNumbers(ctx) } }
                }
            }
            owner.lifecycle.addObserver(watch)
            onDispose { owner.lifecycle.removeObserver(watch) }
        }
        Spacer(Modifier.height(Space.m))
        StatusCard(
            title = if (requiredMissing.isEmpty()) stringResource(R.string.ma_ready_title, agentName()) else pluralStringResource(R.plurals.ma_missing_title, requiredMissing.size, agentName(), requiredMissing.size),
            // What blocks comes first: at 2x the line was cut after the model name and "phone not connected" never
            // showed (Gemini UI P1-1).
            sub = listOfNotNull(
                stringResource(R.string.ma_phone_not_connected).takeUnless { paired },
                models.roles.main?.modelId?.takeIf { modelReady } ?: stringResource(R.string.settings_no_key),
                // 11-29 walk: "· 手机控制已连接" wrapped to a lone "接", and the row below already says 已连接. The
                // header names a problem (not connected), not the normal state.
            ).joinToString(" · "),
            ready = requiredMissing.isEmpty(),
            // F6 (11-29): on a fresh install three zeros say nothing (tt: no meaningless numbers); the tiles come with the first use.
            tiles = if (today.first == 0 && today.second == 0 && models.roles.mainFallbacks.isEmpty()) emptyList() else listOf(
                stringResource(R.string.ma_tile_today) to pluralStringResource(R.plurals.ma_tile_runs, today.first, today.first),
                stringResource(R.string.ma_tile_usage) to stringResource(R.string.ma_usage_tokens, compactCount(today.second)),
                stringResource(R.string.ma_tile_fallbacks) to pluralStringResource(R.plurals.ma_tile_models, models.roles.mainFallbacks.size, models.roles.mainFallbacks.size),
            ),
            onProfile = { go(SettingsPage.Names) },
            onClick = if (requiredMissing.isEmpty()) ({ go(SettingsPage.Setup) }) else fixFirst,
        )

        Section(stringResource(R.string.settings_section_model)) {
            val mainAccount = models.account(models.roles.main?.accountId)
            var searchBackend by remember { mutableStateOf(dev.pocketagent.agent.mika.capabilities.SearchBackend.Free) }
            LaunchedEffect(models) {
                searchBackend = withContext(Dispatchers.IO) {
                    runCatching {
                        dev.pocketagent.agent.mika.capabilities.MikaWebSearch.activeBackend(
                            dev.pocketagent.model.ModelStorage.secrets(ctx),
                        )
                    }.getOrDefault(dev.pocketagent.agent.mika.capabilities.SearchBackend.Free)
                }
            }
            SettingRow(
                stringResource(R.string.ma_role_main),
                value = models.roles.main?.modelId?.takeIf { modelReady } ?: stringResource(R.string.settings_no_key),
                valueColor = if (modelReady) null else t.amberInk,
                valueYields = modelReady,
                sub = listOfNotNull(
                    stringResource(R.string.ma_role_vision_is, when (val v = models.roles.vision) {
                        dev.pocketagent.model.RoleChoice.Off -> stringResource(R.string.ma_vision_off)
                        dev.pocketagent.model.RoleChoice.SameAsMain -> stringResource(R.string.ma_vision_same)
                        is dev.pocketagent.model.RoleChoice.Model -> v.ref.modelId
                    }),
                    // F6: no "0 fallbacks" (UIREVIEW3).
                    models.roles.mainFallbacks.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.ma_fallback_count, it, it) },
                ).joinToString(" · "),
                leading = { ProviderTile(mainAccount?.providerId, mainAccount?.name, dim = !modelReady) },
                onClick = { go(SettingsPage.Model) },
            )
            WebSearchStatusRow(backend = searchBackend, last = true)
        }

        Section(stringResource(R.string.ma_section_phone)) {
            SettingRow(
                stringResource(R.string.setup_title),
                icon = Glyph.Screen,
                iconTone = if (paired) IconTone.Blue else IconTone.Amber,
                sub = stringResource(R.string.ma_phone_sub),
                value = pairingStateText(link),
                valueColor = if (paired) t.green else t.amberInk,
                onClick = { go(SettingsPage.Setup) },
            )
            SettingRow(stringResource(R.string.run_mode), icon = Glyph.Sliders, iconTone = IconTone.Gray, value = stringResource(runModeName(runMode)), onClick = { go(SettingsPage.RunMode) })
            SettingRow(stringResource(R.string.pair_title), icon = Glyph.Link, iconTone = IconTone.Gray, onClick = { go(SettingsPage.Pairing) })
            SettingRow(stringResource(R.string.live_view), icon = Glyph.Monitor, iconTone = IconTone.Gray, value = stringResource(R.string.live_fps_value, fps), onClick = { go(SettingsPage.Live) })
            SettingRow(stringResource(R.string.care_title), icon = Glyph.Bolt, iconTone = IconTone.Gray, last = true, onClick = { go(SettingsPage.Care) })
        }

        Section(stringResource(R.string.settings_section_preferences)) {
            SettingRow(stringResource(R.string.settings_voice), icon = Glyph.Mic, iconTone = IconTone.Gray, value = voiceModeName(voiceMode), onClick = { go(SettingsPage.Voice) })
            SettingRow(
                stringResource(R.string.settings_call),
                icon = Glyph.Phone,
                iconTone = IconTone.Gray,
                value = stringResource(if (callVoice == CallVoice.Tide.id) R.string.call_voice_tide else R.string.call_voice_stella),
                onClick = { go(SettingsPage.Call) },
            )
            SettingRow(stringResource(R.string.settings_shortcuts), icon = Glyph.Pencil, iconTone = IconTone.Gray, value = stringResource(R.string.shortcuts_rows_value, shortcutRows), onClick = { go(SettingsPage.Shortcuts) })
            SettingRow(
                stringResource(R.string.call_settings_appearance),
                icon = Glyph.Palette,
                iconTone = IconTone.Gray,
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
                icon = Glyph.Shield,
                iconTone = IconTone.Gray,
                value = stringResource(if (handsOff) R.string.approval_hands_off else R.string.approval_every),
                last = true,
                onClick = { go(SettingsPage.Approval) },
            )
        }

        Section(stringResource(R.string.ma_section_data)) {
            SettingRow(stringResource(R.string.settings_memory), icon = Glyph.Sparkle, iconTone = IconTone.Gray, onClick = { go(SettingsPage.Memory) })
            SettingRow(stringResource(R.string.settings_routines), icon = Glyph.Repeat, iconTone = IconTone.Gray, onClick = { go(SettingsPage.Routines) })
            SettingRow(
                stringResource(R.string.settings_folders),
                icon = Glyph.Folder,
                iconTone = IconTone.Gray,
                value = if (folderCount == 0) stringResource(R.string.folders_none) else folderCount.toString(),
                onClick = { go(SettingsPage.Folders) },
            )
            SettingRow(stringResource(R.string.settings_schedules), icon = Glyph.Clock, iconTone = IconTone.Gray, onClick = { go(SettingsPage.Schedules) })
            SettingRow(stringResource(R.string.settings_backup), icon = Glyph.Layers, iconTone = IconTone.Gray, last = true, onClick = { go(SettingsPage.Backup) })
        }

        Section(stringResource(R.string.settings_section_about)) {
            SettingRow(stringResource(R.string.settings_welcome_again), icon = Glyph.Retry, iconTone = IconTone.Gray, onClick = onWelcome)
            SettingRow(stringResource(R.string.settings_about), icon = Glyph.Info, iconTone = IconTone.Gray, last = true, onClick = { go(SettingsPage.About) })
        }
    }
}

/** Today's runs and tokens from the usage book (read-only; the session writes it). */
internal fun todayNumbers(ctx: Context): Pair<Int, Int> = runCatching {
    val book = dev.pocketagent.agent.usage.UsageBook.shared(java.io.File(ctx.filesDir, "usage/usage.json"))
    // One user message is one request: its planner retries, failovers and the run that follows all share the id
    // issued when it was sent (closeout R2; the attempt id changes per try and over-counted a 429-then-ok answer).
    book.distinctRequests(days = 1) to book.summary(days = 1).today.tokens
}.getOrDefault(0 to 0)

internal fun compactCount(n: Int): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

/** The settings page's first card (Figma A): the mascot, whether it can work, and today's three numbers. */
@Composable
internal fun WebSearchStatusRow(
    backend: dev.pocketagent.agent.mika.capabilities.SearchBackend,
    last: Boolean = true,
) {
    val isDeepSeek = backend == dev.pocketagent.agent.mika.capabilities.SearchBackend.DeepSeek
    SettingRow(
        title = stringResource(R.string.settings_web_search),
        value = stringResource(if (isDeepSeek) R.string.settings_web_search_deepseek else R.string.settings_web_search_free),
        sub = stringResource(if (isDeepSeek) R.string.settings_web_search_deepseek_sub else R.string.settings_web_search_free_sub),
        icon = Glyph.Search,
        iconTone = IconTone.Gray,
        chevron = false,
        last = last,
        onClick = null,
    )
}

@Composable
private fun StatusCard(title: String, sub: String, ready: Boolean, tiles: List<Pair<String, String>>, onProfile: () -> Unit, onClick: () -> Unit) {
    val t = tint
    Column(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(Radius.group)).background(t.card)
        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val profileLabel = stringResource(R.string.names_title)
            Box(Modifier.size(48.dp).clip(CircleShape).background(t.portrait).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = profileLabel, onClick = onProfile)
                .semantics { contentDescription = profileLabel }, contentAlignment = Alignment.Center) {
                PocketPicture(MascotState.Idle, 48.dp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = TextStyle(color = t.label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
                BasicText(sub, Modifier.padding(top = 2.dp), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
            }
            if (ready) StatusMark(ok = true)
            else dev.pocketagent.appui.ui.kit.MiodoPill(text = stringResource(R.string.settings_status_fix), ink = t.amberInk, ground = t.amberSoft, leadingIcon = Glyph.Wrench)
        }
        if (tiles.isEmpty()) return@Column
        Spacer(Modifier.height(14.dp))
        // Three tiles side by side hold at most ~9 characters each; with large text they cut words ("Fallback/s") and
        // drop the unit, so from 1.5x they become one line per number: label at the start, value at the end.
        if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f) {
            Column(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(Radius.icon)).background(t.page).padding(horizontal = 12.dp, vertical = 4.dp)) {
                tiles.forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(label, Modifier.weight(1f), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
                        BasicText(value, style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                    }
                }
            }
        } else Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tiles.forEach { (label, value) ->
                Column(Modifier.weight(1f).fillMaxHeight().clip(androidx.compose.foundation.shape.RoundedCornerShape(Radius.icon)).background(t.page).padding(horizontal = 12.dp, vertical = 10.dp)) {
                    BasicText(label, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
                    BasicText(value, Modifier.padding(top = 3.dp), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                }
            }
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
                trailing = { if (!handsOff) GlyphIcon(Glyph.Check, tint.blue, size = IconSize.medium, weight = IconStroke.bold) }, onClick = { pick(false) })
            SettingRow(stringResource(R.string.approval_hands_off), sub = stringResource(R.string.approval_hands_off_sub), chevron = false, last = true,
                trailing = { if (handsOff) GlyphIcon(Glyph.Check, tint.blue, size = IconSize.medium, weight = IconStroke.bold) }, onClick = { pick(true) })
        }
    }
}

@Composable
private fun AboutPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty() }
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var logNote by remember { mutableStateOf<String?>(null) }
    val noLog = stringResource(R.string.about_problem_log_none)
    val shareTitle = stringResource(R.string.about_problem_log_share)
    GroupedPage(stringResource(R.string.settings_about), onBack) {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PocketPicture(MascotState.Wave, 96.dp)
            Spacer(Modifier.height(10.dp))
            BasicText(stringResource(R.string.app_name), style = TextStyle(color = t.label, fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
            BasicText(version, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        }
        // The newest run's redacted record, through the diagnostics-only FileProvider (BACKEND-CLOSE-1129).
        Section(footer = stringResource(R.string.about_problem_log_footer)) {
            SettingRow(stringResource(R.string.about_problem_log), value = logNote, last = true, onClick = {
                if (exporting) return@SettingRow
                val s = dev.pocketagent.appui.SessionHolder.session as? dev.pocketagent.agent.EngineSession
                if (s == null) { logNote = noLog; return@SettingRow }
                exporting = true
                scope.launch {
                    val share = runCatching { dev.pocketagent.appui.ProblemLogs.shareIntent(ctx, s) }.getOrNull()
                    exporting = false
                    logNote = if (share == null) noLog else null
                    if (share != null) ctx.startActivity(android.content.Intent.createChooser(share, shareTitle))
                }
            })
        }
        Section(footer = stringResource(R.string.about_port)) {
            SettingRow(stringResource(R.string.about_license), value = "AGPL-3.0", chevron = false, last = true)
        }
        Section(stringResource(R.string.about_oss)) {
            SettingRow("Kyant0/AndroidLiquidGlass", value = "Apache-2.0", chevron = false)
            SettingRow("wangzan101/Mika", value = "Apache-2.0", chevron = false)
            SettingRow("HKUDS/PhoneGo", value = "MIT", chevron = false)
            SettingRow("Poki iOS", value = "MIT", chevron = false)
            SettingRow("lucide-icons/lucide", value = "ISC", chevron = false)
            SettingRow("AndroidX CameraX", value = "Apache-2.0", chevron = false)
            SettingRow("Jetpack Compose", value = "Apache-2.0", chevron = false, last = true)
        }
    }
}
