package dev.pocketagent.appui.ui

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketagent.agent.display.RunRecordStore
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.kit.ActionPillTone
import dev.pocketagent.appui.ui.kit.MiodoActionPill
import dev.pocketagent.appui.ui.kit.MiodoButton
import dev.pocketagent.appui.ui.kit.MiodoButtonStyle
import dev.pocketagent.appui.ui.kit.MiodoPill
import dev.pocketagent.engine.RunRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Redaction helper matching `DiagnosticExport` secret rules for timeline export. */
object RunTimelineExport {
    private val credentialField =
        Regex("""(?i)((?:authorization|(?:api[-_ ]?)?key|access[_-]?token|password|secret)["']?\s*[:=]\s*["']?)(?:bearer\s+)?[^"';,}\s]+""")
    private val bearer = Regex("""\bBearer\s+[^"\s,]+""", RegexOption.IGNORE_CASE)
    private val apiToken = Regex("""\b(?:sk|ghp|github_pat|xoxb|xoxp)[-_][A-Za-z0-9_-]{8,}""")

    fun redactSecrets(raw: String): String {
        var out = credentialField.replace(raw) { it.groupValues[1] + "[redacted]" }
        out = bearer.replace(out, "Bearer [redacted]")
        return apiToken.replace(out, "[redacted]")
    }

    fun formatSummary(record: RunRecord): String {
        val sb = StringBuilder()
        val usage = record.usage()
        sb.append("steps=").append(record.timeline().size)
            .append(", latencyMs=").append(record.modelLatencyMs())
            .append(", tokens=").append(if (usage.known) usage.total else "unknown")
            .append('\n')
        record.timeline().forEach { step ->
            sb.append("#").append(step.index)
                .append(" ").append(step.action)
                .append(step.target?.let { " target=$it" }.orEmpty())
                .append(step.effect?.let { " effect=$it" }.orEmpty())
                .append(" (").append(step.durationMs).append("ms)\n")
        }
        return redactSecrets(sb.toString())
    }
}

/**
 * Convenience entry point loading a stored [RunRecord] by [runId] from `files/runs`.
 */
@Composable
fun RunTimelineSheet(
    runId: String,
    onDismiss: () -> Unit,
    thumbnailDir: File? = null,
    onExport: (() -> Unit)? = null,
    projected: TaskRunCard? = null,
) {
    val ctx = LocalContext.current
    val record = remember(ctx, runId) {
        RunRecordStore(File(ctx.filesDir, "runs")).load(runId) ?: RunRecord()
    }
    RunTimelineSheet(record = record, onDismiss = onDismiss, thumbnailDir = thumbnailDir, onExport = onExport, projected = projected)
}

/**
 * Task step timeline and non-sensitive screenshot frame playback sheet
 * (inspired by Mika's `RunTimelineScreen.kt` & `TaskPlaybackScreen.kt`), consumable by `TaskCard`.
 *
 * Rendered inside a full-screen [Dialog] so calling it from inside a `LazyColumn` item (such as `TaskCard`)
 * never measures `GroupedPage`'s `verticalScroll` under `Constraints.Infinity` (P0 crash fix).
 */
@Composable
fun RunTimelineSheet(
    record: RunRecord,
    onDismiss: () -> Unit,
    thumbnailDir: File? = null,
    onExport: (() -> Unit)? = null,
    projected: TaskRunCard? = null,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        RunTimelineSheetContent(
            record = record,
            onDismiss = onDismiss,
            thumbnailDir = thumbnailDir,
            onExport = onExport,
            projected = projected,
        )
    }
}

@Composable
internal fun RunTimelineSheetContent(
    record: RunRecord,
    onDismiss: () -> Unit,
    thumbnailDir: File? = null,
    onExport: (() -> Unit)? = null,
    projected: TaskRunCard? = null,
) {
    val t = tint
    val ctx = LocalContext.current
    val recordedSteps = remember(record) { record.timeline() }
    val fallbackProcess = remember(projected) { projected?.let { processOf(it) } }
    val fallbackTools = remember(fallbackProcess) {
        fallbackProcess?.log?.filterIsInstance<ProcessLog.Tool>().orEmpty()
    }
    val fallbackThoughts = remember(fallbackProcess) {
        fallbackProcess?.log?.filterIsInstance<ProcessLog.Thought>()?.filter { it.text.isNotBlank() }.orEmpty()
    }
    val stepsCount = if (recordedSteps.isNotEmpty()) recordedSteps.size else fallbackTools.size
    val usage = remember(record) { record.usage() }
    val latencyMs = remember(record) { record.modelLatencyMs() }
    var zoomedImage by remember { mutableStateOf<ImageBitmap?>(null) }

    GroupedPage(
        title = stringResource(R.string.timeline_title),
        onBack = onDismiss,
        action = {
            MiodoActionPill(
                text = stringResource(R.string.timeline_export),
                icon = Glyph.Share,
                tone = ActionPillTone.Tinted,
                onClick = {
                    if (onExport != null) {
                        onExport()
                    } else {
                        val text = RunTimelineExport.formatSummary(record)
                        val share = Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { ctx.startActivity(Intent.createChooser(share, null)) }
                    }
                },
            )
        },
    ) {
        Section(header = stringResource(R.string.timeline_summary)) {
            SettingRow(
                title = stringResource(R.string.timeline_steps_count),
                value = stepsCount.toString(),
                chevron = false,
            )
            SettingRow(
                title = stringResource(R.string.timeline_latency),
                value = "${latencyMs} ms",
                chevron = false,
            )
            SettingRow(
                title = stringResource(R.string.timeline_tokens),
                value = if (usage.known) "${usage.tokensIn} / ${usage.tokensOut}" else stringResource(R.string.timeline_tokens_unknown),
                chevron = false,
                last = true,
            )
        }

        if (fallbackThoughts.isNotEmpty()) {
            Section(header = stringResource(R.string.think_untimed)) {
                fallbackThoughts.forEachIndexed { idx, th ->
                    Box(Modifier.padding(horizontal = Space.m, vertical = Space.xs)) {
                        ThoughtRow(
                            text = th.text,
                            startedAt = th.startedAt,
                            endedAt = th.endedAt ?: th.startedAt,
                            expandedByDefault = idx == fallbackThoughts.lastIndex,
                            timed = th.timed,
                        )
                    }
                    if (idx < fallbackThoughts.lastIndex) {
                        Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
                    }
                }
            }
        }

        Section(header = stringResource(R.string.timeline_steps_header)) {
            if (recordedSteps.isNotEmpty()) {
                recordedSteps.forEachIndexed { idx, step ->
                    TimelineStepRow(
                        step = step,
                        thumbnailDir = thumbnailDir,
                        last = idx == recordedSteps.lastIndex,
                        onPreview = { zoomedImage = it },
                    )
                }
            } else if (fallbackTools.isNotEmpty()) {
                fallbackTools.forEachIndexed { idx, tool ->
                    TimelineFallbackToolRow(
                        index = idx + 1,
                        tool = tool,
                        last = idx == fallbackTools.lastIndex,
                    )
                }
            } else {
                SettingRow(stringResource(R.string.timeline_empty), chevron = false, last = true)
            }
        }
    }

    val preview = zoomedImage
    if (preview != null) {
        Dialog(onDismissRequest = { zoomedImage = null }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.card))
                    .background(t.card)
                    .padding(Space.m),
                verticalArrangement = Arrangement.spacedBy(Space.m),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.image))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = preview,
                        contentDescription = stringResource(R.string.timeline_frame_preview),
                        modifier = Modifier.fillMaxWidth(),
                        contentScale = ContentScale.Fit,
                    )
                }
                MiodoButton(
                    text = stringResource(R.string.task_shot_close),
                    leadingIcon = dev.pocketagent.appui.ui.Glyph.Cross,
                    onClick = { zoomedImage = null },
                    modifier = Modifier.fillMaxWidth(),
                    style = MiodoButtonStyle.Gray,
                )
            }
        }
    }
}

@Composable
private fun TimelineFallbackToolRow(
    index: Int,
    tool: ProcessLog.Tool,
    last: Boolean,
) {
    val t = tint
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MiodoPill(
                text = "#$index",
                ink = t.blueText,
                ground = t.blueSoft,
            )
            Spacer(Modifier.width(Space.m))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    toolText(tool),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium),
                )
                toolHumanDetail(tool)?.let { detail ->
                    BasicText(
                        detail,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
                    )
                }
            }
        }
        if (!last) Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

@Composable
private fun TimelineStepRow(
    step: RunRecord.Step,
    thumbnailDir: File?,
    last: Boolean,
    onPreview: (ImageBitmap) -> Unit,
) {
    val t = tint
    val thumb by produceState<ImageBitmap?>(null, thumbnailDir, step.index) {
        if (thumbnailDir == null) return@produceState
        value = withContext(Dispatchers.IO) {
            val candidate = listOf("${step.index}.jpg", "${step.index}.png", "step_${step.index}.jpg")
                .map { File(thumbnailDir, it) }
                .firstOrNull { it.isFile }
            candidate?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MiodoPill(
                text = "#${step.index}",
                ink = t.blueText,
                ground = t.blueSoft,
            )
            Spacer(Modifier.width(Space.m))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val actionLabel = if (step.action == "answer") step.action else toolName(step.action)
                val outcome = ToolOutcome.entries.firstOrNull { it.name.equals(step.effect, ignoreCase = true) }
                BasicText(
                    if (outcome == null) actionLabel else stringResource(toolLine(outcome), actionLabel),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium),
                )
                val detail = listOfNotNull(
                    sanitizeToolDetail(step.target),
                    if (outcome == null) sanitizeToolDetail(step.effect) else null,
                    "${step.durationMs}ms",
                ).joinToString(" · ")
                BasicText(
                    detail,
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
                )
            }
            val bmp = thumb
            if (bmp != null) {
                Spacer(Modifier.width(Space.s))
                Image(
                    bitmap = bmp,
                    contentDescription = stringResource(R.string.timeline_frame_preview),
                    modifier = Modifier
                        .size(width = 40.dp, height = 64.dp)
                        .clip(RoundedCornerShape(Radius.icon))
                        .clickable(role = Role.Button) { onPreview(bmp) },
                    contentScale = ContentScale.Crop,
                )
            }
        }
        if (!last) Box(Modifier.padding(start = Space.l).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}
