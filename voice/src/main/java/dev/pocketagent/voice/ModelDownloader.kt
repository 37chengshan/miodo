package dev.pocketagent.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** One file to fetch: where from, how big, and the exact bytes it must hash to. */
data class RemoteFile(
    val name: String,
    val url: String,
    val sha256: String,
    val bytes: Long,
)

/**
 * A way to get the model onto the phone. [Archive] is a `.tar.bz2` (one top-level folder, stripped
 * on extraction); [Direct] is the same files served individually by another mirror.
 */
sealed interface ModelSource {
    data class Archive(val file: RemoteFile) : ModelSource
    data class Direct(val files: List<RemoteFile>) : ModelSource
}

/**
 * What the phone installs. The archive is the upstream GitHub release; the mirror serves the very
 * same two files (the hashes below match both), which is why switching source cannot change what
 * ends up on disk. Nothing here is bundled in the APK.
 */
object SenseVoiceModel {

    const val MODEL_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
    const val MODEL_BYTES = 239_233_841L
    const val TOKENS_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
    const val TOKENS_BYTES = 315_894L

    const val ARCHIVE_SHA256 = "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e"
    const val ARCHIVE_BYTES = 163_002_883L

    const val GITHUB_ARCHIVE =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"

    /** Mirror of the same release files (works where github.com is slow); hf-mirror answers in CN. */
    const val MIRROR_BASE =
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"

    val sources: List<ModelSource> = listOf(
        ModelSource.Archive(RemoteFile("sensevoice-int8.tar.bz2", GITHUB_ARCHIVE, ARCHIVE_SHA256, ARCHIVE_BYTES)),
        ModelSource.Direct(
            listOf(
                RemoteFile(ModelFiles.MODEL, "$MIRROR_BASE/model.int8.onnx", MODEL_SHA256, MODEL_BYTES),
                RemoteFile(ModelFiles.TOKENS, "$MIRROR_BASE/tokens.txt", TOKENS_SHA256, TOKENS_BYTES),
            ),
        ),
    )
}

enum class DownloadPhase { Idle, Downloading, Verifying, Extracting, Done, Failed, Cancelled }

/** [fraction] is 0..1 for the current phase; [detail] names the source being tried. */
data class DownloadState(
    val phase: DownloadPhase,
    val fraction: Float = 0f,
    val detail: String? = null,
    val message: String? = null,
)

/** A download that could not finish; the message is for the settings page, and holds no key. */
class ModelDownloadException(message: String) : Exception(message)

/**
 * Fetches, verifies and installs the offline model.
 *
 * - Sources are tried in order; a failure (network, bad checksum, missing file) moves to the next.
 * - Downloads resume: the `.part` file keeps what arrived, and the next attempt sends
 *   `Range: bytes=<have>-`. A server that answers 200 instead of 206 restarts from zero.
 * - Every byte is checked: the archive against its sha256 before extraction, then the two model
 *   files against theirs, so a mirror that serves something else cannot poison the install.
 * - The install is atomic-ish: files land in place only after verification, and [isInstalled] is
 *   false until both files are complete.
 */
class ModelDownloader(
    private val dir: File,
    private val http: OkHttpClient = DEFAULT_DOWNLOAD_HTTP,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val sources: List<ModelSource> = SenseVoiceModel.sources,
    /** File name -> sha256 that must be on disk when the install finishes. */
    private val expected: Map<String, String> = mapOf(
        ModelFiles.MODEL to SenseVoiceModel.MODEL_SHA256,
        ModelFiles.TOKENS to SenseVoiceModel.TOKENS_SHA256,
    ),
    /** File name -> exact byte count required on disk (defaults to SenseVoice constants when matching SHA-256). */
    private val expectedBytes: Map<String, Long> = defaultExpectedBytes(expected),
) {

    private val cache = File(dir, ".part")
    private val extracting = File(dir, ".extracting")
    private val _progress = MutableStateFlow(DownloadState(DownloadPhase.Idle))
    val progress: StateFlow<DownloadState> = _progress.asStateFlow()

    @Volatile
    private var cancelled = false

    fun isInstalled(): Boolean = installed(dir)

    /** Downloads and installs under the global [downloadMutex]; throws [ModelDownloadException] when every source failed. */
    suspend fun download() {
        downloadMutex.withLock {
            cancelled = false
            if (isInstalled()) {
                _progress.value = DownloadState(DownloadPhase.Done)
                return
            }
            try {
                withContext(Dispatchers.IO) { run() }
            } catch (e: CancellationException) {
                _progress.value = DownloadState(DownloadPhase.Cancelled)
                throw e
            } catch (e: ModelDownloadException) {
                _progress.value = DownloadState(DownloadPhase.Failed, message = e.message)
                throw e
            }
        }
    }

    fun cancel() {
        cancelled = true
    }

    /** Removes the installed model and any partial download or staging directory. */
    fun delete() {
        cancel()
        cache.deleteRecursively()
        extracting.deleteRecursively()
        dir.listFiles()?.forEach { if (!it.name.startsWith(".")) it.deleteRecursively() }
        _progress.value = DownloadState(DownloadPhase.Idle)
    }

    private suspend fun run() {
        dir.mkdirs()
        cache.mkdirs()
        var lastError: String? = null
        for (source in sources) {
            if (cancelled) throw CancellationException("cancelled")
            val needed = requiredBytes(source)
            val free = freeSpace(dir)
            if (free < needed) {
                throw ModelDownloadException("空间不足：需要约 ${needed / 1024 / 1024} MB，可用 ${free / 1024 / 1024} MB")
            }
            try {
                install(source)
                _progress.value = DownloadState(DownloadPhase.Done)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        throw ModelDownloadException(lastError ?: "所有下载源都失败了")
    }

    private suspend fun install(source: ModelSource) {
        when (source) {
            is ModelSource.Archive -> {
                val part = File(cache, source.file.name + ".part")
                fetch(source.file, part, label = "GitHub")
                _progress.value = DownloadState(DownloadPhase.Verifying, detail = "GitHub")
                verify(part, source.file.sha256, source.file.bytes)
                _progress.value = DownloadState(DownloadPhase.Extracting, detail = "GitHub")
                extractAtomically(part, dir)
                part.delete()
            }

            is ModelSource.Direct -> {
                extracting.deleteRecursively()
                extracting.mkdirs()
                try {
                    val total = source.files.sumOf { it.bytes }.coerceAtLeast(1)
                    var doneBefore = 0L
                    val staged = ArrayList<Pair<File, File>>(source.files.size)
                    for (file in source.files) {
                        val part = File(cache, file.name + ".part")
                        fetch(file, part, label = "镜像", baseBytes = doneBefore, totalBytes = total)
                        verify(part, file.sha256, file.bytes)
                        val stageFile = File(extracting, file.name)
                        moveIntoPlace(part, stageFile)
                        staged += stageFile to File(dir, file.name)
                        doneBefore += file.bytes
                    }
                    verifyDirectory(extracting)
                    for ((stageFile, target) in staged) {
                        moveIntoPlace(stageFile, target)
                    }
                } finally {
                    extracting.deleteRecursively()
                }
            }
        }
        verifyInstalled()
    }

    private suspend fun fetch(remote: RemoteFile, part: File, label: String, baseBytes: Long = 0, totalBytes: Long = remote.bytes) {
        val have = part.length()
        if (have == remote.bytes) return
        if (have > remote.bytes) part.delete()
        val start = if (part.exists()) part.length() else 0L
        _progress.value = DownloadState(
            phase = DownloadPhase.Downloading,
            fraction = if (totalBytes > 0) (baseBytes + start).toFloat() / totalBytes else 0f,
            detail = label,
        )
        val request = Request.Builder()
            .url(remote.url)
            .apply { if (start > 0) header("Range", "bytes=$start-") }
            .get()
            .build()
        val call = http.newCall(request)
        call.execute().use { response ->
            val append = start > 0 && response.code == 206
            if (response.code != 200 && response.code != 206) {
                throw ModelDownloadException("下载失败 HTTP ${response.code}")
            }
            val body = response.body ?: throw ModelDownloadException("下载失败：空响应")
            val source = body.source()
            part.parentFile?.mkdirs()
            val sinkStream = if (append) FileOutputStream(part, true) else FileOutputStream(part)
            sinkStream.use { sink ->
                val buffer = ByteArray(64 * 1024)
                var written = if (append) start else 0L
                while (true) {
                    if (cancelled) {
                        call.cancel()
                        throw CancellationException("cancelled")
                    }
                    val read = source.read(buffer)
                    if (read == -1) break
                    sink.write(buffer, 0, read)
                    written += read
                    if (written > remote.bytes) throw ModelDownloadException("下载内容超过预期大小")
                    _progress.value = DownloadState(
                        phase = DownloadPhase.Downloading,
                        fraction = if (totalBytes > 0) ((baseBytes + written).toFloat() / totalBytes).coerceIn(0f, 1f) else 0f,
                        detail = label,
                    )
                }
            }
        }
        coroutineContext.ensureActive()
        if (part.length() != remote.bytes) {
            throw ModelDownloadException("下载不完整：${part.length()}/${remote.bytes} 字节")
        }
    }

    private fun verify(file: File, sha256: String, expectedLength: Long? = null) {
        if (!file.isFile) throw ModelDownloadException("文件缺失：${file.name}")
        if (expectedLength != null && file.length() != expectedLength) {
            file.delete()
            throw ModelDownloadException("校验失败：${file.name} 大小异常 (${file.length()}/$expectedLength)")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(sha256, ignoreCase = true)) {
            file.delete()
            throw ModelDownloadException("校验失败：${file.name}")
        }
    }

    /**
     * Extracts [archive] into an isolated `.extracting` staging folder, verifies all expected files
     * (size + SHA-256) inside staging, and only then atomically moves them into [dest]. A failed or
     * cancelled extraction never leaves a half-written model in [dest].
     */
    private fun extractAtomically(archive: File, dest: File) {
        dest.mkdirs()
        extracting.deleteRecursively()
        extracting.mkdirs()
        try {
            val stagingRoot = extracting.canonicalFile
            val extractedFiles = LinkedHashSet<String>()
            BufferedInputStream(archive.inputStream()).use { input ->
                BZip2CompressorInputStream(input, true).use { bzip ->
                    TarArchiveInputStream(bzip).use { tar ->
                        while (true) {
                            if (cancelled) throw CancellationException("cancelled")
                            val entry = tar.nextEntry ?: break
                            val name = entry.name.removePrefix("./")
                            if (entry.isDirectory) continue
                            val stripped = if (name.contains('/')) name.substringAfter('/') else name
                            if (stripped.isEmpty()) continue
                            val out = File(extracting, stripped)
                            if (!out.canonicalPath.startsWith(stagingRoot.path + File.separator)) {
                                throw ModelDownloadException("压缩包路径非法")
                            }
                            out.parentFile?.mkdirs()
                            out.outputStream().use { tar.copyTo(it) }
                            extractedFiles += stripped
                        }
                    }
                }
            }
            verifyDirectory(extracting)
            val toPromote = if (expected.isNotEmpty()) expected.keys else extractedFiles
            for (name in toPromote) {
                val stagedFile = File(extracting, name)
                if (stagedFile.isFile) {
                    moveIntoPlace(stagedFile, File(dest, name))
                }
            }
        } finally {
            extracting.deleteRecursively()
        }
    }

    private fun verifyDirectory(target: File) {
        _progress.value = DownloadState(DownloadPhase.Verifying, fraction = 1f, detail = "校验模型")
        try {
            for ((name, sha256) in expected) {
                verify(File(target, name), sha256, expectedBytes[name])
            }
        } catch (e: ModelDownloadException) {
            throw ModelDownloadException("模型校验失败：${e.message}")
        }
        if (!installed(target)) throw ModelDownloadException("模型安装不完整")
    }

    private fun moveIntoPlace(part: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(
                part.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
        }
    }

    private fun verifyInstalled() {
        verifyDirectory(dir)
    }

    private fun requiredBytes(source: ModelSource): Long {
        val downloads = when (source) {
            is ModelSource.Archive -> source.file.bytes
            is ModelSource.Direct -> source.files.sumOf { it.bytes }
        }
        // Room for the archive/files plus what they expand to, with a margin.
        return downloads + SenseVoiceModel.MODEL_BYTES + SenseVoiceModel.TOKENS_BYTES + 16L * 1024 * 1024
    }

    private fun installed(target: File): Boolean {
        if (expected.isEmpty()) {
            val model = File(target, ModelFiles.MODEL)
            val tokens = File(target, ModelFiles.TOKENS)
            return model.length() > 0 && tokens.length() > 0
        }
        return expected.keys.all { name ->
            val file = File(target, name)
            if (!file.isFile || file.length() <= 0L) return@all false
            val requiredBytes = expectedBytes[name]
            requiredBytes == null || file.length() == requiredBytes
        }
    }

    companion object {
        /** Global mutex serializing downloads and atomic extraction across callers. */
        private val downloadMutex = Mutex()

        private fun defaultExpectedBytes(expected: Map<String, String>): Map<String, Long> = buildMap {
            if (expected[ModelFiles.MODEL] == SenseVoiceModel.MODEL_SHA256) {
                put(ModelFiles.MODEL, SenseVoiceModel.MODEL_BYTES)
            }
            if (expected[ModelFiles.TOKENS] == SenseVoiceModel.TOKENS_SHA256) {
                put(ModelFiles.TOKENS, SenseVoiceModel.TOKENS_BYTES)
            }
        }
    }
}

/** Model downloads are large and can be slow: no read timeout, generous connect, no retries of our own. */
internal val DEFAULT_DOWNLOAD_HTTP: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(true)
    .retryOnConnectionFailure(true)
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()
