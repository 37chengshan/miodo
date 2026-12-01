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
import dev.pocketagent.agent.display.RunRecordStore
import dev.pocketagent.appui.R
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
) {
    val ctx = LocalContext.current
    val record = remember(ctx, runId) {
        RunRecordStore(File(ctx.filesDir, "runs")).load(runId) ?: RunRecord()
    }
    RunTimelineSheet(record = record, onDismiss = onDismiss, thumbnailDir = thumbnailDir, onExport = onExport)
}

/**
 * Task step timeline and non-sensitive screenshot frame playback sheet
 * (inspired by Mika's `RunTimelineScreen.kt` & `TaskPlaybackScreen.kt`), consumable by `TaskCard`.
 */
@Composable
fun RunTimelineSheet(
    record: RunRecord,
    onDismiss: () -> Unit,
    thumbnailDir: File? = null,
    onExport: (() -> Unit)? = null,
) {
    val t = tint
    val ctx = LocalContext.current
    val steps = remember(record) { record.timeline() }
    val usage = remember(record) { record.usage() }
    val latencyMs = remember(record) { record.modelLatencyMs() }
    var zoomedImage by remember { mutableStateOf<ImageBitmap?>(null) }

    GroupedPage(
        title = stringResource(R.string.timeline_title),
        onBack = onDismiss,
        action = {
            BasicText(
                stringResource(R.string.timeline_export),
                Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button) {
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
                    }
                    .padding(horizontal = Space.m, vertical = Space.xs),
                style = TextStyle(color = t.blueText, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold),
            )
        },
    ) {
        Section(header = stringResource(R.string.timeline_summary)) {
            SettingRow(
                title = stringResource(R.string.timeline_steps_count),
                value = steps.size.toString(),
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

        Section(header = stringResource(R.string.timeline_steps_header)) {
            if (steps.isEmpty()) {
                SettingRow(stringResource(R.string.timeline_empty), chevron = false, last = true)
            } else {
                steps.forEachIndexed { idx, step ->
                    TimelineStepRow(
                        step = step,
                        thumbnailDir = thumbnailDir,
                        last = idx == steps.lastIndex,
                        onPreview = { zoomedImage = it },
                    )
                }
            }
        }
    }

    val preview = zoomedImage
    if (preview != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { zoomedImage = null }) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.card))
                    .background(Color.Black)
                    .clickable(role = Role.Button) { zoomedImage = null }
                    .padding(Space.m),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = preview,
                    contentDescription = stringResource(R.string.timeline_frame_preview),
                    modifier = Modifier.fillMaxWidth(),
                    contentScale = ContentScale.Fit,
                )
            }
        }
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
                BasicText(
                    step.action,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium),
                )
                val detail = listOfNotNull(
                    step.target?.takeIf { it.isNotBlank() },
                    step.effect?.takeIf { it.isNotBlank() },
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
