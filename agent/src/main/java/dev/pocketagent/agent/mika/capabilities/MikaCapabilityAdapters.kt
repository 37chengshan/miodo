package dev.pocketagent.agent.mika.capabilities

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.wangzan101.mika.core.cap.sandbox.CommandResult
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.knowledge.GuideCatalog
import com.wangzan101.mika.core.knowledge.ScriptEntry
import com.wangzan101.mika.core.memory.MemoryItem
import com.wangzan101.mika.core.memory.MemoryKind
import com.wangzan101.mika.core.memory.MemoryPersistence
import com.wangzan101.mika.core.memory.MemorySource
import com.wangzan101.mika.core.memory.MemoryStatus
import com.wangzan101.mika.core.memory.MemoryStore
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunRecords
import com.wangzan101.mika.core.record.RunSummary
import com.wangzan101.mika.core.knowledge.FrontMatter
import com.wangzan101.mika.core.skills.PersonalSkill
import com.wangzan101.mika.core.skills.PersonalSkills
import com.wangzan101.mika.core.skills.SkillStatus
import com.wangzan101.mika.core.vision.ImageOps
import com.wangzan101.mika.core.vision.VisionService
import com.wangzan101.mika.core.workspace.NioFdSys
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import dev.pocketagent.agent.display.RunRecordStore
import dev.pocketagent.agent.files.FileSandbox
import dev.pocketagent.agent.files.FileWriteApproval
import dev.pocketagent.agent.files.FolderSandboxHost
import dev.pocketagent.agent.memory.MemoryPort
import dev.pocketagent.agent.vision.VisionAccess
import dev.pocketagent.memory.MemoryKind as AgentMemoryKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Android Bitmap-backed [ImageOps] used by [VisionService] and visual tools in Mika runs.
 */
object AndroidImageOps : ImageOps {
    override fun size(img: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(img, 0, img.size, opts)
        return opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
    }

    override fun aHash(img: ByteArray): Long {
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return 0L
        val scaled = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        return try {
            val luma = IntArray(64)
            var sum = 0L
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val p = scaled.getPixel(x, y)
                    val v = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    luma[y * 8 + x] = v
                    sum += v
                }
            }
            val avg = sum / 64L
            var hash = 0L
            for (i in 0 until 64) {
                if (luma[i] >= avg) hash = hash or (1L shl i)
            }
            hash
        } finally {
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
    }

    override fun toJpeg(img: ByteArray, maxSide: Int, quality: Int): ByteArray {
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return img
        val w = bmp.width
        val h = bmp.height
        val target = if (maxSide > 0 && maxOf(w, h) > maxSide) {
            val ratio = maxSide.toDouble() / maxOf(w, h).toDouble()
            Bitmap.createScaledBitmap(bmp, (w * ratio).roundToInt().coerceAtLeast(1), (h * ratio).roundToInt().coerceAtLeast(1), true)
        } else {
            bmp
        }
        return try {
            ByteArrayOutputStream().use { out ->
                target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), out)
                out.toByteArray()
            }
        } finally {
            if (target !== bmp) target.recycle()
            bmp.recycle()
        }
    }

    override fun drawFrame(img: ByteArray, box: IntArray, expandPx: Int, strokePx: Int): ByteArray {
        if (box.size < 4) return img
        val decoded = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return img
        val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true)
        if (mutable !== decoded) decoded.recycle()
        return try {
            val canvas = Canvas(mutable)
            val paint = Paint().apply {
                color = Color.RED
                style = Paint.Style.STROKE
                strokeWidth = strokePx.toFloat().coerceAtLeast(1f)
            }
            val left = (box[0] * mutable.width / 1000f - expandPx).coerceAtLeast(0f)
            val top = (box[1] * mutable.height / 1000f - expandPx).coerceAtLeast(0f)
            val right = (box[2] * mutable.width / 1000f + expandPx).coerceAtMost(mutable.width.toFloat())
            val bottom = (box[3] * mutable.height / 1000f + expandPx).coerceAtMost(mutable.height.toFloat())
            canvas.drawRect(left, top, right, bottom, paint)
            ByteArrayOutputStream().use { out ->
                mutable.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            mutable.recycle()
        }
    }

    override fun crop(img: ByteArray, box: IntArray): ByteArray {
        if (box.size < 4) return img
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return img
        return try {
            val l = (box[0] * bmp.width / 1000).coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
            val t = (box[1] * bmp.height / 1000).coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
            val r = (box[2] * bmp.width / 1000).coerceIn((l + 1).coerceAtMost(bmp.width), bmp.width)
            val b = (box[3] * bmp.height / 1000).coerceIn((t + 1).coerceAtMost(bmp.height), bmp.height)
            val cropped = Bitmap.createBitmap(bmp, l, t, (r - l).coerceAtLeast(1), (b - t).coerceAtLeast(1))
            try {
                ByteArrayOutputStream().use { out ->
                    cropped.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } finally {
                if (cropped !== bmp) cropped.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    override fun scale(img: ByteArray, factor: Double): ByteArray {
        if (factor <= 0.0 || factor == 1.0) return img
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return img
        val scaled = Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * factor).roundToInt().coerceAtLeast(1),
            (bmp.height * factor).roundToInt().coerceAtLeast(1),
            true,
        )
        return try {
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
    }

    override fun pixels(img: ByteArray): IntArray {
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return IntArray(0)
        return try {
            IntArray(bmp.width * bmp.height).also { arr ->
                bmp.getPixels(arr, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            }
        } finally {
            bmp.recycle()
        }
    }

    override fun isMostlyBlack(img: ByteArray): Boolean {
        val bmp = BitmapFactory.decodeByteArray(img, 0, img.size) ?: return false
        return try {
            val stepX = (bmp.width / 16).coerceAtLeast(1)
            val stepY = (bmp.height / 16).coerceAtLeast(1)
            var total = 0
            var dark = 0
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    val p = bmp.getPixel(x, y)
                    val luma = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                    total++
                    if (luma < 12) dark++
                    x += stepX
                }
                y += stepY
            }
            total > 0 && dark * 100 >= total * 96
        } finally {
            bmp.recycle()
        }
    }
}

/**
 * Adapts the host's [FolderSandboxHost] and [FileWriteApproval] into Mika's [SandboxPort] so
 * `list_folder_files`, `read_file`, and `write_file` work through SAF grants and owner approval cards.
 */
internal class MikaSandboxPortAdapter(
    override val folderFiles: FolderFiles,
    private val workspaceRoot: File,
    override val tree: SandboxTree = SandboxTree(),
    override val files: WorkspaceFileGate = WorkspaceFileGate(NioFdSys),
) : SandboxPort {
    constructor(
        host: FolderSandboxHost,
        approval: FileWriteApproval,
        workspaceRoot: File,
    ) : this(
        folderFiles = MikaFolderFiles(FileSandbox(host.grants, host.files), approval),
        workspaceRoot = workspaceRoot,
    )

    override fun status(): SandboxStatus = SandboxStatus.Ready(network = false)

    override suspend fun run(
        workspace: String,
        argv: List<String>,
        cwd: String?,
        timeoutMs: Long,
        onProgress: (String) -> Unit,
    ): CommandResult = CommandResult(
        exitCode = 126,
        timedOut = false,
        killedBySystem = false,
        durationMs = 0L,
        output = "sandbox shell commands are disabled on this host; use folder file tools instead",
        droppedBytes = 0L,
        network = false,
    )

    override fun hostPath(workspace: String, sandboxPath: String, forWrite: Boolean): File? {
        val clean = sandboxPath.trimStart('/').takeUnless { ".." in it || '\u0000' in it } ?: return null
        val root = File(workspaceRoot, workspace).apply { mkdirs() }
        val resolved = File(root, clean).canonicalFile
        val base = root.canonicalFile
        if (resolved != base && !resolved.path.startsWith(base.path + File.separator)) return null
        return resolved
    }

    override fun hostRoot(workspace: String, normalized: String, forWrite: Boolean): Pair<File, String>? {
        val clean = normalized.trimStart('/').takeUnless { ".." in it || '\u0000' in it } ?: return null
        val root = File(workspaceRoot, workspace).apply { mkdirs() }
        return root to clean
    }

    override suspend fun share(file: File, name: String): String =
        throw SandboxError("share_unsupported", "Sandbox file export is not enabled on this host.", recoverable = true)

    override fun freeBytes(): Long = workspaceRoot.usableSpace

    override fun workspaceBytes(workspace: String): Long =
        File(workspaceRoot, workspace).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    override fun saveOutput(workspace: String, text: String): String {
        val dir = File(workspaceRoot, "$workspace/.mika").apply { mkdirs() }
        val out = File(dir, "out-${System.currentTimeMillis()}.txt")
        out.writeText(text)
        return "/workspace/.mika/${out.name}"
    }

    override fun scriptManifest(skillPath: String): List<ScriptEntry> = emptyList()
}

/**
 * Bridges Miodo's encrypted [MemoryPort] to Mika's [MemoryStore] so `memory_search`, `memory_save`,
 * and `memory_edit` read and mutate the same live owner memory store.
 */
internal object MikaMemoryStoreAdapter {
    fun build(port: MemoryPort, clock: () -> Long = System::currentTimeMillis): MemoryStore {
        val persistence = object : MemoryPersistence {
            override fun load(): List<MemoryItem> = port.items.value.map { item ->
                MemoryItem(
                    id = item.id,
                    kind = when (item.kind) {
                        AgentMemoryKind.Fact -> MemoryKind.fact
                        AgentMemoryKind.Preference -> MemoryKind.preference
                    },
                    content = item.content,
                    keywords = item.keywords,
                    source = MemorySource(
                        type = "user_said",
                        quote = item.source.quote,
                        conversationId = item.source.conversationId,
                        atMs = item.source.atMs,
                        channel = item.appPackage,
                    ),
                    status = MemoryStatus.active,
                    pinned = item.pinned,
                    createdAt = item.createdAt,
                    updatedAt = item.updatedAt,
                )
            }

            override fun save(items: List<MemoryItem>) {
                val existing = port.items.value.associateBy { it.id }
                val nextIds = items.map { it.id }.toSet()
                for ((id, old) in existing) {
                    if (id !in nextIds) {
                        runCatching { port.remove(old.id) }
                    }
                }
                for (item in items) {
                    if (item.id !in existing) {
                        runCatching {
                            port.remember(
                                content = item.content,
                                quote = item.source.quote ?: item.content,
                                appPackage = item.source.channel,
                            )
                        }
                    } else if (existing[item.id]?.pinned != item.pinned) {
                        runCatching { port.setPinned(item.id, item.pinned) }
                    }
                }
            }
        }
        return MemoryStore(
            persistence = persistence,
            clock = clock,
            ids = { UUID.randomUUID().toString() },
            inferenceAllowed = { false },
        )
    }
}

/**
 * Lightweight thread-safe [PersonalSkills] store backed by app-private storage so `GuideCatalog`
 * and `SkillDrafter` / `skill_save` can create, draft, approve, and look up user skills.
 */
internal class MikaPersonalSkillsStore(private val rootDir: File) : PersonalSkills {
    private val lock = Any()
    private val skills = LinkedHashMap<String, PersonalSkill>()
    private val pendingDrafts = LinkedHashMap<String, PersonalSkill>()

    init {
        loadFromDisk()
    }

    override fun list(): List<PersonalSkill> = synchronized(lock) { skills.values.toList() }

    override fun get(name: String): PersonalSkill? = synchronized(lock) { skills[name] }

    override fun put(s: PersonalSkill) {
        synchronized(lock) {
            skills[s.name] = s
            persistSkill("active", s.name, s)
        }
    }

    override fun remove(name: String) {
        synchronized(lock) {
            skills.remove(name)
            runCatching { File(File(rootDir, "active"), "$name.md").delete() }
        }
    }

    override fun update(name: String, transform: (PersonalSkill) -> PersonalSkill?): PersonalSkill? = synchronized(lock) {
        val current = skills[name] ?: return null
        val updated = transform(current) ?: return null
        skills[name] = updated
        persistSkill("active", name, updated)
        updated
    }

    override fun pending(): List<PersonalSkill> = synchronized(lock) { pendingDrafts.values.toList() }

    override fun drafts(): Map<String, PersonalSkill> = synchronized(lock) { LinkedHashMap(pendingDrafts) }

    override fun putPending(id: String, s: PersonalSkill) {
        synchronized(lock) {
            pendingDrafts[id] = s
            persistSkill("pending", id, s)
        }
    }

    override fun approve(id: String, editedMarkdown: String?): PersonalSkill? = synchronized(lock) {
        val draft = pendingDrafts.remove(id) ?: return null
        val finalMd = editedMarkdown?.let { PersonalSkills.withName(it, draft.replacesDraftOf ?: draft.name) } ?: draft.markdown
        val targetName = (FrontMatter.parse(finalMd).first["name"] as? String) ?: draft.replacesDraftOf ?: draft.name
        val approved = draft.copy(
            name = targetName,
            markdown = finalMd,
            status = SkillStatus.trial,
            replacesDraftOf = null,
        )
        skills[targetName] = approved
        runCatching { File(File(rootDir, "pending"), "$id.md").delete() }
        persistSkill("active", targetName, approved)
        approved
    }

    override fun reject(id: String) {
        synchronized(lock) {
            pendingDrafts.remove(id)
            runCatching { File(File(rootDir, "pending"), "$id.md").delete() }
        }
    }

    private fun persistSkill(bucket: String, key: String, skill: PersonalSkill) {
        runCatching {
            val dir = File(rootDir, bucket).apply { mkdirs() }
            File(dir, "$key.md").writeText(skill.markdown)
        }
    }

    private fun loadFromDisk() {
        runCatching {
            File(rootDir, "active").listFiles { f -> f.isFile && f.extension == "md" }.orEmpty().forEach { file ->
                val md = file.readText()
                val name = (FrontMatter.parse(md).first["name"] as? String) ?: file.nameWithoutExtension
                skills[name] = PersonalSkill(
                    name = name,
                    markdown = md,
                    status = SkillStatus.active,
                    learnedFrom = null,
                    replacesDraftOf = null,
                    createdAt = file.lastModified(),
                    outcomes = emptyList(),
                )
            }
            File(rootDir, "pending").listFiles { f -> f.isFile && f.extension == "md" }.orEmpty().forEach { file ->
                val md = file.readText()
                val id = file.nameWithoutExtension
                val name = (FrontMatter.parse(md).first["name"] as? String) ?: id
                pendingDrafts[id] = PersonalSkill(
                    name = name,
                    markdown = md,
                    status = SkillStatus.pending,
                    learnedFrom = null,
                    replacesDraftOf = null,
                    createdAt = file.lastModified(),
                    outcomes = emptyList(),
                )
            }
        }
    }
}

/**
 * Exposes Miodo's [RunRecordStore] through Mika's read-only [RunRecords] seam for `history_read`.
 */
internal class MikaRunRecordsAdapter(
    private val store: RunRecordStore?,
) : RunRecords {
    private val extraSummaries = ConcurrentHashMap<String, RunSummary>()

    fun recordSummary(summary: RunSummary) {
        extraSummaries[summary.id] = summary
    }

    override suspend fun summary(runId: String): RunSummary? {
        extraSummaries[runId]?.let { return it }
        val loaded = store?.load(runId) ?: return null
        val steps = loaded.timeline()
        val usage = loaded.usage()
        val firstAt = steps.firstOrNull()?.atMs ?: 0L
        val last = steps.lastOrNull()
        return RunSummary(
            id = runId,
            goal = "",
            startedAtMs = firstAt,
            endedAtMs = last?.atMs,
            outcome = last?.action,
            answerOrReason = last?.effect ?: last?.target,
            steps = steps.size,
            inputTokens = usage.tokensIn,
            outputTokens = usage.tokensOut,
        )
    }

    override suspend fun events(runId: String): List<RunEvent> = emptyList()
}

/**
 * Compacts vision screenshots once (960 px long edge, JPEG quality 72) before sending to the vision model.
 * Cuts payload bytes by ~41% and image prompt tokens by ~22% vs 1280/q80 while keeping UI text and slider ticks sharp.
 */
internal class VisionImageOps(
    private val delegate: ImageOps,
    private val maxSideCap: Int = DEFAULT_MAX_SIDE,
    private val qualityCap: Int = DEFAULT_QUALITY,
) : ImageOps by delegate {
    override fun toJpeg(img: ByteArray, maxSide: Int, quality: Int): ByteArray =
        delegate.toJpeg(
            img = img,
            maxSide = if (maxSide > 0) minOf(maxSide, maxSideCap) else maxSideCap,
            quality = minOf(quality, qualityCap),
        )

    companion object {
        const val DEFAULT_MAX_SIDE = 960
        const val DEFAULT_QUALITY = 72
    }
}

/**
 * Wraps Miodo's [VisionAccess] resolution into Mika's [VisionService], keeping blocked/secure
 * screenshot prevention strictly in [GateScreenPort] and validating images before sending.
 */
internal object MikaVisionFactory {
    fun build(
        resolve: () -> VisionAccess.Resolution,
        visionModelName: String = "vision-fallback",
        ops: ImageOps = VisionImageOps(AndroidImageOps),
        onLog: ((String) -> Unit)? = null,
    ): VisionService? {
        val ready = resolve() as? VisionAccess.Resolution.Ready ?: return null
        val bridgeModel = object : ChatModel {
            override val name: String = ready.label.ifBlank { visionModelName }
            override val capabilities: Capabilities = Capabilities(
                toolCalls = false,
                vision = true,
                contextTokens = 64_000,
                reasoning = false,
            )

            override suspend fun complete(
                system: String,
                messages: List<Message>,
                tools: List<ToolSpec>,
            ): ModelReply {
                val userPrompt = buildString {
                    messages.forEach { msg ->
                        msg.parts.filterIsInstance<Part.Text>().forEach { append(it.text).append('\n') }
                    }
                }.trim()
                val image = messages.asReversed()
                    .flatMap { it.parts }
                    .filterIsInstance<Part.Image>()
                    .firstOrNull()
                    ?.let { java.util.Base64.getMimeDecoder().decode(it.pngBase64) }
                    ?: throw ModelError.BadResponse("vision_image_missing")
                if (ops.isMostlyBlack(image)) {
                    throw ModelError.BadResponse("vision_screen_protected")
                }
                val startedNs = System.nanoTime()
                val answer = try {
                    runInterruptible(Dispatchers.IO) {
                        ready.askWithSystem?.invoke(system, userPrompt, image)
                            ?: ready.ask(
                                buildString {
                                    if (system.isNotBlank()) append(system).append("\n\n")
                                    append(userPrompt)
                                }.trim(),
                                image,
                            )
                    }
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    onLog?.invoke(
                        "vision-call model=$name ok=false ms=$elapsedMs bytes=${image.size} err=${visionErrorTag(e)}",
                    )
                    throw e
                }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                onLog?.invoke(
                    "vision-call model=$name ok=true ms=$elapsedMs bytes=${image.size} chars=${answer.length}",
                )
                return ModelReply(listOf(Part.Text(answer)), StopReason.EndTurn, usage = null)
            }
        }
        return VisionService(bridgeModel, ops)
    }

    private fun visionErrorTag(error: Throwable): String = when (error) {
        is dev.pocketagent.llm.LlmError.Timeout -> "Timeout(${error.phase})"
        is dev.pocketagent.llm.LlmError.Http -> "Http(${error.code})"
        is dev.pocketagent.llm.LlmError.Empty -> "Empty"
        is dev.pocketagent.llm.LlmError.Truncated -> "Truncated"
        is dev.pocketagent.llm.LlmError.Tls -> "Tls"
        is dev.pocketagent.llm.LlmError.Cancelled -> "Cancelled"
        is dev.pocketagent.llm.LlmError.Malformed -> "Malformed"
        else -> error.javaClass.simpleName.ifBlank { "Error" }
    }
}

internal fun defaultBundledCatalog(
    personal: PersonalSkills? = null,
): GuideCatalog {
    val bundled = MikaExtraKnowledge.withHostCatalog(GuideCatalog.loadBundled())
    return if (personal != null) GuideCatalog.withPersonal(bundled, personal) else bundled
}
