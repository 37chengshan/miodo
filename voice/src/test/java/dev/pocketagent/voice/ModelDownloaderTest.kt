package dev.pocketagent.voice

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The downloader against MockWebServer: plain files and the tar.bz2, checksum verification, Range
 * resume, mirror fallback, the free-space guard and delete. The real 163 MB model is never fetched.
 */
class ModelDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val modelBytes = ByteArray(2_048) { (it % 251).toByte() }
    private val tokensBytes = "a b c\n".toByteArray()
    private val modelSha = sha256(modelBytes)
    private val tokensSha = sha256(tokensBytes)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun dir(): File = temp.newFolder()

    private fun direct(base: String, modelSha: String = this.modelSha) = ModelSource.Direct(
        listOf(
            RemoteFile(ModelFiles.MODEL, "$base/model.int8.onnx", modelSha, modelBytes.size.toLong()),
            RemoteFile(ModelFiles.TOKENS, "$base/tokens.txt", tokensSha, tokensBytes.size.toLong()),
        ),
    )

    private fun archive(base: String, sha: String = sha256(archiveBytes())) = ModelSource.Archive(
        RemoteFile("sensevoice.tar.bz2", "$base/sensevoice.tar.bz2", sha, archiveBytes().size.toLong()),
    )

    private fun archiveBytes(): ByteArray = tarBz2(
        mapOf(ModelFiles.MODEL to modelBytes, ModelFiles.TOKENS to tokensBytes),
    )

    private fun downloader(
        target: File,
        sources: List<ModelSource>,
        free: Long = 10_000_000_000L,
    ) = ModelDownloader(
        dir = target,
        http = OkHttpClient.Builder().followRedirects(true).build(),
        freeSpace = { free },
        sources = sources,
        expected = mapOf(ModelFiles.MODEL to modelSha, ModelFiles.TOKENS to tokensSha),
    )

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun serveFiles() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tokensBytes)))
    }

    @Test
    fun plainFilesAreDownloadedAndVerified() = runBlocking {
        val target = dir()
        serveFiles()
        val downloader = downloader(target, listOf(direct(base())))

        downloader.download()

        assertTrue(downloader.isInstalled())
        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
        assertArrayEquals(tokensBytes, File(target, ModelFiles.TOKENS).readBytes())
        assertEquals(DownloadPhase.Done, downloader.progress.value.phase)
        assertEquals(2, server.requestCount)
        assertEquals("no partial files are left behind", 0, File(target, ".part").listFiles()?.size ?: 0)
    }

    @Test
    fun aChecksumMismatchFailsOverToTheNextSource() = runBlocking {
        val target = dir()
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes)))
        // The first source's model hash is wrong, so its download must be rejected and deleted.
        val wrong = direct(base(), modelSha = sha256("something else".toByteArray()))
        val good = direct(base())
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tokensBytes)))

        val downloader = downloader(target, listOf(wrong, good))
        downloader.download()

        assertTrue(downloader.isInstalled())
        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
        assertTrue("both sources were tried", server.requestCount >= 3)
    }

    @Test
    fun allSourcesFailingIsAnErrorAndInstallsNothing() {
        val target = dir()
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes)))
        val downloader = downloader(target, listOf(direct(base(), modelSha = sha256("nope".toByteArray()))))

        val error = assertThrows(ModelDownloadException::class.java) { runBlocking { downloader.download() } }

        assertTrue(error.message!!.contains("校验失败"))
        assertFalse(downloader.isInstalled())
        assertEquals(DownloadPhase.Failed, downloader.progress.value.phase)
    }

    @Test
    fun aPartialFileIsResumedWithARangeRequest() = runBlocking {
        val target = dir()
        val part = File(target, ".part").apply { mkdirs() }
        val already = modelBytes.size / 2
        File(part, ModelFiles.MODEL + ".part").writeBytes(modelBytes.copyOf(already))
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setBody(okio.Buffer().write(modelBytes.copyOfRange(already, modelBytes.size))),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tokensBytes)))

        downloader(target, listOf(direct(base()))).download()

        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("bytes=$already-", first.getHeader("Range"))
        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
    }

    @Test
    fun aServerIgnoringRangeRestartsTheFile() = runBlocking {
        val target = dir()
        val part = File(target, ".part").apply { mkdirs() }
        File(part, ModelFiles.MODEL + ".part").writeBytes(modelBytes.copyOf(600))
        // 200 instead of 206: the body is the whole file and must replace, not append.
        serveFiles()

        downloader(target, listOf(direct(base()))).download()

        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
    }

    @Test
    fun anArchiveIsVerifiedAndExtractedFlat() = runBlocking {
        val target = dir()
        val bytes = archiveBytes()
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(bytes)))

        val downloader = downloader(target, listOf(archive(base())))
        downloader.download()

        assertTrue(downloader.isInstalled())
        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
        assertArrayEquals(tokensBytes, File(target, ModelFiles.TOKENS).readBytes())
        assertFalse("the archive folder must not survive", File(target, "sherpa-onnx-sense-voice-fixture").exists())
    }

    @Test
    fun anArchiveWithABadChecksumIsNeverExtracted() {
        val target = dir()
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(archiveBytes())))
        val downloader = downloader(target, listOf(archive(base(), sha = sha256("bad".toByteArray()))))

        assertThrows(ModelDownloadException::class.java) { runBlocking { downloader.download() } }
        assertFalse(downloader.isInstalled())
        assertFalse(File(target, ModelFiles.MODEL).exists())
    }

    @Test
    fun insufficientSpaceFailsBeforeAnyRequest() {
        val target = dir()
        val downloader = downloader(target, listOf(direct(base())), free = 1_000L)

        val error = assertThrows(ModelDownloadException::class.java) { runBlocking { downloader.download() } }

        assertTrue(error.message!!.contains("空间不足"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun deleteRemovesTheModelAndTheProgressGoesIdle() = runBlocking {
        val target = dir()
        serveFiles()
        val downloader = downloader(target, listOf(direct(base())))
        downloader.download()
        assertTrue(downloader.isInstalled())

        downloader.delete()

        assertFalse(downloader.isInstalled())
        assertEquals(0, target.listFiles()?.size ?: 0)
        assertEquals(DownloadPhase.Idle, downloader.progress.value.phase)
    }

    @Test
    fun progressMovesThroughDownloadingAndDone() = runBlocking {
        val target = dir()
        serveFiles()
        val downloader = downloader(target, listOf(direct(base())))
        val seen = java.util.concurrent.CopyOnWriteArrayList<DownloadPhase>()
        val job = launch { downloader.progress.collect { seen.add(it.phase) } }

        downloader.download()
        withTimeout(2_000) { downloader.progress.first { it.phase == DownloadPhase.Done } }
        job.cancel()

        assertTrue("saw downloading: $seen", seen.contains(DownloadPhase.Downloading))
        assertTrue("saw done: $seen", seen.contains(DownloadPhase.Done))
    }

    @Test
    fun anAlreadyInstalledModelIsNotDownloadedAgain() = runBlocking {
        val target = dir()
        target.mkdirs()
        File(target, ModelFiles.MODEL).writeBytes(modelBytes)
        File(target, ModelFiles.TOKENS).writeBytes(tokensBytes)
        val downloader = downloader(target, listOf(direct(base())))

        downloader.download()

        assertTrue(downloader.isInstalled())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aRedirectIsFollowedForDownloads() = runBlocking {
        // GitHub answers release downloads with a 302; unlike the API clients this one follows it.
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", server.url("/real/model.int8.onnx")),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tokensBytes)))
        val target = dir()

        downloader(target, listOf(direct(base()))).download()

        assertArrayEquals(modelBytes, File(target, ModelFiles.MODEL).readBytes())
        server.takeRequest(5, TimeUnit.SECONDS) // the original request that got the 302
        assertEquals("/real/model.int8.onnx", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    /**
     * CI-DEFLAKE-2: the tar.bz2 fixture is the same bytes every time it is built.
     *
     * The archive tests declare the download's size and checksum from one `tarBz2()` call and serve the bytes of
     * another. Without a fixed entry modification time commons-compress stamps each entry with "now" rounded down to
     * the second, so a build a second later differs in the tar header — and bzip2 turns that into a different
     * *length* (810 vs 812 bytes measured here; CI saw 806 against a declared 810). The downloader then failed a
     * correct download with "下载不完整", which named neither the fixture nor the clock. This pins what the other
     * archive tests assume: two builds, one second apart, are byte-identical.
     */
    @Test
    fun theArchiveFixtureIsTheSameBytesEveryTimeItIsBuilt() {
        val first = archiveBytes()
        // Cross the second boundary: the tar header's mtime has one-second resolution, so this is the smallest wait
        // that can show the difference the missing timestamp caused.
        Thread.sleep(1_100)
        val second = archiveBytes()

        assertArrayEquals("a fixture with a build time is not a fixture", first, second)
    }

    @Test
    fun extractionFailureInStagingLeavesDestinationCleanAndDeletesExtractingDir() {
        val target = dir()
        val archiveData = tarBz2(
            mapOf(
                ModelFiles.MODEL to modelBytes,
                ModelFiles.TOKENS to "wrong-tokens".toByteArray(),
            ),
        )
        val archiveSha = sha256(archiveData)
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(archiveData)))

        val downloader = downloader(
            target,
            listOf(ModelSource.Archive(RemoteFile("bad-tokens.tar.bz2", "${base()}/a.tar.bz2", archiveSha, archiveData.size.toLong()))),
        )

        assertThrows(ModelDownloadException::class.java) { runBlocking { downloader.download() } }
        assertFalse("destination must not retain partially promoted model", File(target, ModelFiles.MODEL).exists())
        assertFalse("destination must not retain bad tokens", File(target, ModelFiles.TOKENS).exists())
        assertFalse("temporary .extracting directory must be cleaned up", File(target, ".extracting").exists())
        assertFalse(downloader.isInstalled())
    }

    @Test
    fun concurrentDownloadsAreSerializedByGlobalMutex() = runBlocking {
        val target = dir()
        val firstStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val requests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val count = requests.incrementAndGet()
                return when (request.path) {
                    "/model.int8.onnx" -> {
                        if (count == 1) {
                            firstStarted.countDown()
                            allowFinish.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setResponseCode(200).setBody(okio.Buffer().write(modelBytes))
                    }
                    "/tokens.txt" -> MockResponse().setResponseCode(200).setBody(okio.Buffer().write(tokensBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val firstDownloader = downloader(target, listOf(direct(base())))
        val secondDownloader = downloader(target, listOf(direct(base())))

        val job1 = async(kotlinx.coroutines.Dispatchers.Default) { firstDownloader.download() }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        val job2 = async(kotlinx.coroutines.Dispatchers.Default) { secondDownloader.download() }
        Thread.sleep(50)
        allowFinish.countDown()

        job1.await()
        job2.await()

        assertTrue(firstDownloader.isInstalled())
        assertTrue(secondDownloader.isInstalled())
        assertEquals("second download sees installed model under mutex without re-fetching", 2, requests.get())
    }

    @Test
    fun defaultSenseVoiceSizeCheckRejectsTruncatedModelFile() {
        val target = dir()
        target.mkdirs()
        // Write tiny/truncated files when using default SenseVoice SHA/size expectations.
        File(target, ModelFiles.MODEL).writeBytes(ByteArray(1_024))
        File(target, ModelFiles.TOKENS).writeBytes(ByteArray(64))

        val defaultDownloader = ModelDownloader(dir = target)
        assertFalse("truncated model must not pass MODEL_BYTES check", defaultDownloader.isInstalled())
    }
}
