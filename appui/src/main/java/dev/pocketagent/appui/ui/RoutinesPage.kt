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
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.replay.Route
import dev.pocketagent.agent.mika.capabilities.MikaRouteStore
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.kit.MiodoPill
import dev.pocketagent.m0c.routines.RoutinePreferenceKeys
import java.io.File

/**
 * Learned task routes / routines settings page (inspired by Poki's `Routines.swift`),
 * wired directly to [MikaRouteStore] (`files/routes`) and `"app"` SharedPreferences (`RoutinePreferenceKeys`).
 */
@Composable
fun RoutinesPage(
    onBack: () -> Unit,
    routes: List<Route>? = null,
    onRunRoute: ((Route) -> Unit)? = null,
) {
    val t = tint
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences("app", Context.MODE_PRIVATE) }
    val store = remember(ctx, routes) { if (routes == null) MikaRouteStore(File(ctx.filesDir, "routes")) else null }

    var version by remember { mutableIntStateOf(0) }
    var replayEnabled by remember { mutableStateOf(prefs.getBoolean(RoutinePreferenceKeys.REPLAY_ENABLED, false)) }
    var recordEnabled by remember { mutableStateOf(prefs.getBoolean(RoutinePreferenceKeys.RECORD_ENABLED, false)) }
    var deleteTarget by remember { mutableStateOf<Route?>(null) }

    val activeRoutes = if (routes != null) routes else remember(store, version) { store!!.all() }

    GroupedPage(stringResource(R.string.settings_routines), onBack) {
        Section(footer = stringResource(R.string.routines_switch_footer)) {
            SettingRow(
                title = stringResource(R.string.routines_replay_toggle),
                sub = stringResource(R.string.routines_replay_sub),
                chevron = false,
                trailing = {
                    SwitchDot(replayEnabled, stringResource(R.string.routines_replay_toggle)) {
                        replayEnabled = !replayEnabled
                        prefs.edit().putBoolean(RoutinePreferenceKeys.REPLAY_ENABLED, replayEnabled).apply()
                    }
                },
                onClick = {
                    replayEnabled = !replayEnabled
                    prefs.edit().putBoolean(RoutinePreferenceKeys.REPLAY_ENABLED, replayEnabled).apply()
                },
            )
            SettingRow(
                title = stringResource(R.string.routines_record_toggle),
                sub = stringResource(R.string.routines_record_sub),
                chevron = false,
                last = true,
                trailing = {
                    SwitchDot(recordEnabled, stringResource(R.string.routines_record_toggle)) {
                        recordEnabled = !recordEnabled
                        prefs.edit().putBoolean(RoutinePreferenceKeys.RECORD_ENABLED, recordEnabled).apply()
                    }
                },
                onClick = {
                    recordEnabled = !recordEnabled
                    prefs.edit().putBoolean(RoutinePreferenceKeys.RECORD_ENABLED, recordEnabled).apply()
                },
            )
        }

        Section(
            header = stringResource(R.string.routines_list_header),
            footer = stringResource(R.string.routines_stale_hint),
        ) {
            if (activeRoutes.isEmpty()) {
                SettingRow(stringResource(R.string.routines_empty), chevron = false, last = true)
            } else {
                activeRoutes.forEachIndexed { idx, route ->
                    val stale = isRouteStale(route)
                    val pkgLabel = route.packages.firstOrNull()?.let { appDisplayName(ctx, it) }
                        ?: stringResource(R.string.routines_any_app)
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .padding(start = Space.l, end = Space.m, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                                    BasicText(
                                        route.template,
                                        modifier = Modifier.weight(1f, fill = false),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium),
                                    )
                                    if (stale) {
                                        MiodoPill(
                                            text = stringResource(R.string.routines_stale),
                                            ink = t.red,
                                            ground = t.red.copy(alpha = 0.14f),
                                        )
                                    }
                                }
                                BasicText(
                                    stringResource(
                                        R.string.routines_meta,
                                        pkgLabel,
                                        route.steps.size,
                                        route.successes,
                                    ),
                                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
                                )
                            }
                            Spacer(Modifier.width(Space.s))
                            if (onRunRoute != null && !route.disabled) {
                                Box(
                                    Modifier
                                        .clip(CircleShape)
                                        .background(t.blueSoft)
                                        .clickable(role = Role.Button) { onRunRoute(route) }
                                        .padding(horizontal = Space.m, vertical = 6.dp),
                                ) {
                                    BasicText(
                                        stringResource(R.string.routines_run),
                                        style = TextStyle(color = t.blueText, fontSize = IosType.caption, fontWeight = FontWeight.SemiBold),
                                    )
                                }
                                Spacer(Modifier.width(Space.xs))
                            }
                            SwitchDot(!route.disabled) {
                                store?.update(route.id) { current ->
                                    val reenable = current.disabled
                                    current.copy(
                                        disabled = !reenable,
                                        consecutiveMisses = if (reenable) 0 else current.consecutiveMisses,
                                    )
                                }
                                version++
                            }
                            Spacer(Modifier.width(Space.xs))
                            Box(
                                Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(t.tertiaryFill)
                                    .clickable(role = Role.Button) { deleteTarget = route },
                                contentAlignment = Alignment.Center,
                            ) {
                                GlyphIcon(Glyph.Cross, t.red, size = IconSize.small)
                            }
                        }
                        if (idx != activeRoutes.lastIndex) {
                            Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
                        }
                    }
                }
            }
        }
    }

    val pendingDelete = deleteTarget
    if (pendingDelete != null) {
        ConfirmCard(
            title = stringResource(R.string.routines_delete_title),
            body = pendingDelete.template,
            confirm = stringResource(R.string.delete),
            cancel = stringResource(R.string.cancel),
            onConfirm = {
                deleteTarget = null
                store?.remove(pendingDelete.id)
                version++
            },
            onCancel = { deleteTarget = null },
        )
    }
}

internal fun isRouteStale(route: Route): Boolean = route.disabled || route.consecutiveMisses >= 2

private fun appDisplayName(ctx: Context, pkg: String): String = try {
    val pm = ctx.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (_: PackageManager.NameNotFoundException) {
    pkg
}
