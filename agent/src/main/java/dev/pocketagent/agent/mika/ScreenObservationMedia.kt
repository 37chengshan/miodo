package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ScreenCheck
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenEvent
import com.wangzan101.mika.core.uistate.ScreenFacts
import com.wangzan101.mika.core.uistate.ScreenState
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.uistate.normalize
import com.wangzan101.mika.core.visual.FrameGrid
import dev.pocketagent.agent.crossapp.WeChatBoundIdentity
import dev.pocketagent.agent.crossapp.WeChatIdentityBinder
import dev.pocketagent.agent.crossapp.WeChatIdentityFrame
import dev.pocketagent.agent.crossapp.WeChatIdentityProducer
import dev.pocketagent.agent.crossapp.WeChatIdentityProof
import dev.pocketagent.agent.crossapp.WeChatIdentityStrength
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.AccessibilityEventHub
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.m0c.display.OcrLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure-JVM frame wrapper so [ScreenObservationMedia] can be unit-tested without Android Bitmaps or [dev.pocketagent.m0c.M0cService].
 */
internal data class CapturedScreenFrame(
    val png: ByteArray,
    val originX: Int = 0,
    val originY: Int = 0,
    val windowWidth: Int = 0,
    val windowHeight: Int = 0,
)

internal data class OcrPage(val lines: List<OcrLine>, val composer: dev.pocketagent.contracts.Bounds?)

/**
 * Media, diagnosis and event-stream backing for [GateScreenPort] (Gap #7).
 *
 * Bridges the host's existing device capabilities (`M0cService.captureScreenFrame`, `MlKitOcr`,
 * `M0cService.eventHub`, `M0cService.currentContentVersion`) into Mika's [com.wangzan101.mika.core.uistate.ScreenPort]
 * read-only observation methods:
 *  - `screenshotPng` / `isProtected` / `frameGrid`
 *  - `readVisibleText` (on-device OCR normalized to 0–999 screen coordinates)
 *  - `checkScreen` (delegated to Mika's [ScreenDiagnosis.classify])
 *  - `awaitChange` / `nextEvent` / `watchEvents` (subscriber-scoped accessibility event waiters)
 *
 * Every capture path refuses when [Observation.blockedApp] is true so blocked apps never leak pixels or text.
 */
internal class ScreenObservationMedia(
    private val captureFrame: suspend (allowed: Set<String>) -> CapturedScreenFrame? = { null },
    private val captureWasProtected: () -> Boolean = { false },
    private val sampleGrid: (ByteArray) -> FrameGrid? = { null },
    private val ocrRead: suspend (ByteArray) -> List<OcrLine> = { emptyList() },
    private val displaySize: () -> Pair<Int, Int> = { 0 to 0 },
    private val composerBox: (CapturedScreenFrame, Observation) -> dev.pocketagent.contracts.Bounds? = { _, _ -> null },
    private val eventHub: AccessibilityEventHub? = null,
    private val contentVersion: () -> Long? = { null },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val displayId: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
    private val targetPackage: String? = null,
    private val displayExists: () -> Boolean = { true },
    private val mainScreenTopPackage: () -> String? = { null },
    private val captureRefusal: () -> String = { "none" },
    private val captureWasProtectedFor: (displayId: Int, windowId: Int?) -> Boolean = { _, _ -> captureWasProtected() },
    private val leaseIdProvider: () -> String? = { null },
    private val weChatIdentityProducer: WeChatIdentityProducer? = null,
    private val weChatIdentityBinder: WeChatIdentityBinder? = WeChatIdentityBinder(),
) {
    private data class BoundOcrFrame(
        val displayId: Int,
        val windowId: Int,
        val leaseId: String?,
        val digest: String,
    )

    @Volatile
    private var lastProbedFrame: WeChatIdentityFrame? = null

    @Volatile
    private var lastOcrFrame: BoundOcrFrame? = null

    @Volatile
    private var probedOcrDigest: String? = null

    fun weChatFrame(
        obs: Observation,
        frameId: String? = null,
        navigationId: String? = null,
    ): WeChatIdentityFrame = WeChatIdentityFrame.of(
        observation = obs,
        leaseId = runCatching { leaseIdProvider() }.getOrNull(),
        frameId = frameId,
        navigationId = navigationId,
    )

    fun bindWeChatFrame(obs: Observation, frameDigest: String) {
        val windowId = foregroundWindowId(obs) ?: -1
        val leaseId = runCatching { leaseIdProvider() }.getOrNull()
        lastOcrFrame = BoundOcrFrame(obs.displayId, windowId, leaseId, frameDigest)
        val probed = lastProbedFrame ?: return
        if (probed.displayId != obs.displayId ||
            probed.windowId != windowId ||
            probed.leaseId != leaseId
        ) {
            weChatIdentityBinder?.invalidate()
            lastProbedFrame = null
            probedOcrDigest = null
            return
        }
        val expectedDigest = probedOcrDigest
        if (expectedDigest == null) {
            probedOcrDigest = frameDigest
        } else if (expectedDigest != frameDigest) {
            weChatIdentityBinder?.invalidate()
            lastProbedFrame = null
            probedOcrDigest = null
        }
    }

    fun latestWeChatIdentity(obs: Observation): WeChatBoundIdentity? {
        val probed = lastProbedFrame ?: return null
        val frame = weChatFrame(obs, frameId = probed.frameId, navigationId = probed.navigationId)
        return weChatIdentityBinder?.boundIdentityFor(obs, frame)
    }

    /**
     * W2 strong identity probe via [weChatIdentityProducer].
     *
     * Never falls back to OCR or title text; refuses non-host sources, unknown foreground windows (`windowId < 0`),
     * blocked apps, and cross-frame/cross-window/cross-lease/cross-display mismatches.
     */
    suspend fun probeWeChatIdentity(
        obs: Observation,
        frameId: String? = null,
        navigationId: String? = null,
    ): WeChatIdentityProof? {
        if (obs.blockedApp) return null
        if (frameId.isNullOrBlank() || navigationId.isNullOrBlank()) return null
        val frame = weChatFrame(obs, frameId = frameId, navigationId = navigationId)
        if (frame.windowId < 0 || frame.pkg != WeChatIdentityFrame.PACKAGE || !frame.hasRequiredIds()) return null
        val producer = weChatIdentityProducer ?: return null
        val fact = runCatching { producer.produce(obs, frame) }.getOrNull() ?: return null
        if (!fact.source.canProveStrong) return null
        if (!fact.binding.matches(frame)) return null
        val boundFact = fact.copy(binding = frame)
        val proof = boundFact.toProof()
        if (proof.assess(titlePresent = true, currentFrame = frame) != WeChatIdentityStrength.STRONG) return null
        val binder = weChatIdentityBinder
        if (binder != null) {
            binder.bind(boundFact) ?: return null
        }
        lastProbedFrame = frame
        probedOcrDigest = lastOcrFrame
            ?.takeIf { it.displayId == frame.displayId && it.windowId == frame.windowId && it.leaseId == frame.leaseId }
            ?.digest
        return proof
    }
    fun lastCaptureRefusal(): String = runCatching { captureRefusal() }.getOrDefault("none")

    private fun isProtectedRefusal(obs: Observation): Boolean =
        runCatching { captureWasProtectedFor(displayId, foregroundWindowId(obs)) }.getOrDefault(false)

    /**
     * Specific, machine-readable reason why [obs] has no operable foreground window on [displayId],
     * paired with [GateFailureMessages.hintFor] so the model never receives a vague "cannot read screen".
     */
    fun unreadableCode(obs: Observation): String {
        if (obs.blockedApp) return "blocked_app"
        if (isProtectedRefusal(obs)) return "screenshot_secure"
        val onVirtual = displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID
        if (onVirtual && !runCatching { displayExists() }.getOrDefault(true)) return "display_lost"
        if (obs.windows.isEmpty()) {
            val target = targetPackage?.takeIf { it.isNotBlank() }
            val mainTop = if (onVirtual) runCatching { mainScreenTopPackage() }.getOrNull()?.takeIf { it.isNotBlank() } else null
            if (target != null && mainTop == target) return "escaped_to_main"
            if (onVirtual && target != null) return "app_process_gone"
        }
        return "no_foreground_window"
    }

    private data class RecentCapturedFrame(
        val displayId: Int,
        val generation: Long,
        val capturedAtMs: Long,
        val frame: CapturedScreenFrame,
    )

    @Volatile
    private var recentOcrFrame: RecentCapturedFrame? = null

    fun invalidateFrameCache() {
        recentOcrFrame = null
    }

    suspend fun screenshotPng(obs: Observation): ByteArray? {
        if (obs.blockedApp) return null
        val cached = recentOcrFrame
        if (cached != null &&
            cached.displayId == obs.displayId &&
            cached.generation == obs.generation &&
            (nowMs() - cached.capturedAtMs) in 0L..OCR_FRAME_REUSE_WINDOW_MS
        ) {
            return cached.frame.png
        }
        return runCatching { captureFrame(allowedPackages(obs))?.png }.getOrNull()
    }

    /**
     * Synchronous protected check for snapshot rendering: scoped to `(displayId, foregroundWindowId)` so a prior
     * window's FLAG_SECURE refusal never sticks to a different window or display.
     */
    fun isProtectedCached(obs: Observation): Boolean = obs.blockedApp || isProtectedRefusal(obs)

    /**
     * Fresh protected check: never short-circuits on a stale previous capture refusal. When the prior refusal for
     * this display+window was `screenshot_secure`, tries a fresh capture first and only reports `true` if that
     * fresh capture still fails with `screenshot_secure`.
     */
    suspend fun isProtected(obs: Observation): Boolean {
        if (obs.blockedApp) return true
        if (!isProtectedRefusal(obs)) return false
        val fresh = runCatching { captureFrame(allowedPackages(obs)) }.getOrNull()
        if (fresh != null) return false
        return isProtectedRefusal(obs)
    }

    suspend fun frameGrid(obs: Observation): FrameGrid? {
        if (obs.blockedApp) return null
        val png = screenshotPng(obs) ?: return null
        return runCatching { sampleGrid(png) }.getOrNull()
    }

    /**
     * The frame's OCR lines with **pixel** bounds, for [OcrObservation].
     *
     * Unlike [readVisibleText], which normalizes to Mika's 0–999 grid, this keeps the frame's own pixels and adds
     * the crop origin: the gate's coordinate taps and the gesture injector both take display pixels.
     */
    suspend fun readOcrPage(obs: Observation): OcrPage? {
        if (!ObservationFacts.isWeakTreeForOcr(obs)) return null
        val frame = runCatching { captureFrame(allowedPackages(obs)) }.getOrNull() ?: return null
        recentOcrFrame = RecentCapturedFrame(obs.displayId, obs.generation, nowMs(), frame)
        val lines = runCatching { ocrRead(frame.png) }.getOrNull() ?: return null
        val translated = lines.map { line ->
            if (line.bounds.size < 4) return@map line
            line.copy(
                bounds = listOf(
                    line.bounds[0] + frame.originX,
                    line.bounds[1] + frame.originY,
                    line.bounds[2] + frame.originX,
                    line.bounds[3] + frame.originY,
                ),
            )
        }
        return OcrPage(translated, composerBox(frame, obs))
    }

    suspend fun readVisibleText(obs: Observation, frameWidth: Int, frameHeight: Int): List<VisibleTextLine>? {
        if (obs.blockedApp) return null
        val frame = runCatching { captureFrame(allowedPackages(obs)) }.getOrNull() ?: return null
        val lines = runCatching { ocrRead(frame.png) }.getOrNull() ?: return null
        val (dispW, dispH) = displaySize()
        val width = dispW.takeIf { it > 0 } ?: frameWidth.takeIf { it > 0 } ?: frame.windowWidth
        val height = dispH.takeIf { it > 0 } ?: frameHeight.takeIf { it > 0 } ?: frame.windowHeight
        return lines.mapNotNull { line ->
            val text = line.text.trim()
            if (text.isEmpty() || line.bounds.size < 4) return@mapNotNull null
            val left = line.bounds[0] + frame.originX
            val top = line.bounds[1] + frame.originY
            val right = line.bounds[2] + frame.originX
            val bottom = line.bounds[3] + frame.originY
            VisibleTextLine(
                text = text,
                bounds = listOf(
                    normalize(left, width),
                    normalize(top, height),
                    normalize(right, width),
                    normalize(bottom, height),
                ),
                confidence = line.confidence,
            )
        }
    }

    suspend fun checkScreen(obs: Observation): ScreenCheck {
        val currentApp = foregroundPkg(obs)
        if (obs.blockedApp) {
            return ScreenCheck(
                state = ScreenState.PROTECTED,
                currentApp = currentApp,
                needsHuman = true,
                takeoverReason = "protected",
                cause = "App (${currentApp ?: targetPackage ?: "unknown"}) is on the protected blocklist (banking/wallet/password manager) and cannot be read.",
            )
        }
        val onVirtual = displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID
        if (onVirtual && !runCatching { displayExists() }.getOrDefault(true)) {
            return ScreenCheck(
                state = ScreenState.CAPTURE_UNAVAILABLE,
                currentApp = currentApp ?: targetPackage,
                needsHuman = true,
                takeoverReason = "display_lost",
                cause = "The virtual display (id=$displayId) is no longer present (wireless debugging or helper process disconnected).",
            )
        }
        val hasWindow = obs.windows.isNotEmpty()
        if (!hasWindow && onVirtual) {
            val target = targetPackage?.takeIf { it.isNotBlank() }
            val mainTop = runCatching { mainScreenTopPackage() }.getOrNull()?.takeIf { it.isNotBlank() }
            if (target != null && mainTop == target) {
                return ScreenCheck(
                    state = ScreenState.BLANK,
                    currentApp = target,
                    needsHuman = true,
                    takeoverReason = "escaped_to_main",
                    cause = "Target app ($target) jumped to the main screen instead of the virtual display. Ask the user or continue on the main screen.",
                )
            }
            if (target != null) {
                return ScreenCheck(
                    state = ScreenState.BLANK,
                    currentApp = null,
                    needsHuman = false,
                    takeoverReason = null,
                    cause = "Target app ($target) has no window on the virtual display (its window closed or the system killed the process). Relaunch the app or report that it closed.",
                )
            }
        }
        val readableElements = obs.elements.count { e ->
            !e.sensitiveField && (
                !e.label.isNullOrBlank() || !e.value.isNullOrBlank() || e.actionable || e.scrollable
                )
        }
        val texts = obs.elements
            .filterNot { it.sensitiveField }
            .flatMap { listOfNotNull(it.label, it.value) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val passwordField = obs.elements.any { it.sensitiveField }

        val v0 = contentVersion()
        val changing = if (v0 != null) {
            sleep(CHANGE_PROBE_MS)
            contentVersion() != v0
        } else {
            false
        }

        // Probe via a fresh capture when a window has no readable elements OR when the prior refusal on this
        // display+window was FLAG_SECURE — never short-circuit on a stale prior capture refusal.
        val blackFrames = mutableListOf<Boolean>()
        if (hasWindow && (readableElements == 0 || isProtectedRefusal(obs))) {
            val freshPng = screenshotPng(obs)
            if (freshPng == null) {
                if (isProtectedRefusal(obs)) {
                    return ScreenCheck(
                        state = ScreenState.PROTECTED,
                        currentApp = currentApp,
                        needsHuman = true,
                        takeoverReason = "protected",
                        cause = "Current screen (${currentApp ?: targetPackage ?: "unknown"}) is protected by FLAG_SECURE and hides itself from screenshots.",
                    )
                }
                if (readableElements == 0) {
                    val refusal = lastCaptureRefusal().takeIf { it.isNotBlank() && it != "none" }
                    if (refusal != null) {
                        return ScreenCheck(
                            state = ScreenState.CAPTURE_UNAVAILABLE,
                            currentApp = currentApp,
                            needsHuman = true,
                            takeoverReason = ScreenDiagnosis.DISPLAY_CAPTURE,
                            cause = "Window (${currentApp ?: "unknown"}) exposes 0 accessibility nodes and screen capture failed ($refusal). Do not spin blindly; call hand_to_user.",
                        )
                    }
                }
            } else if (readableElements == 0) {
                val g1 = runCatching { sampleGrid(freshPng) }.getOrNull()
                if (g1 != null) {
                    blackFrames += isBlackFrame(g1)
                    if (blackFrames.last()) {
                        sleep(SECOND_FRAME_DELAY_MS)
                        val g2 = frameGrid(obs)
                        if (g2 != null) blackFrames += isBlackFrame(g2)
                    }
                }
            }
        }

        return ScreenDiagnosis.classify(
            ScreenFacts(
                currentApp = currentApp,
                hasWindow = hasWindow,
                readableElements = readableElements,
                changing = changing,
                blackFrames = blackFrames,
                texts = texts,
                passwordField = passwordField,
                anyWindow = hasWindow,
                foregroundApp = currentApp,
            ),
        )
    }

    suspend fun awaitChange(timeoutMs: Long): Boolean {
        val timeout = timeoutMs.coerceAtLeast(0L)
        if (timeout == 0L) return false
        val hub = eventHub
        if (hub != null) {
            val changed = CompletableDeferred<Boolean>()
            val unsubscribe = hub.subscribe { signal ->
                if (AccessibilityEventHub.matchesDisplay(signal, displayId)) changed.complete(true)
            }
            return try {
                withTimeoutOrNull(timeout) { changed.await() } == true
            } finally {
                unsubscribe()
            }
        }
        val startVersion = contentVersion()
        if (startVersion != null) {
            val deadline = nowMs() + timeout
            while (nowMs() < deadline) {
                if (contentVersion() != startVersion) return true
                sleep(minOf(POLL_STEP_MS, (deadline - nowMs()).coerceAtLeast(1L)))
            }
            return contentVersion() != startVersion
        }
        sleep(timeout)
        return false
    }

    suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long): ScreenEvent? {
        val hub = eventHub ?: return null
        val timeout = timeoutMs.coerceAtLeast(0L)
        val matched = CompletableDeferred<ScreenEvent>()
        val unsubscribe = hub.subscribe { signal ->
            if (AccessibilityEventHub.matches(signal, kind, packageName, displayId)) {
                matched.complete(ScreenEvent(signal.type, signal.packageName, signal.text))
            }
        }
        return try {
            withTimeoutOrNull(timeout) { matched.await() }
        } finally {
            unsubscribe()
        }
    }

    suspend fun watchEvents(
        kind: String,
        packageName: String?,
        durationMs: Long,
        maxEvents: Int,
    ): List<ScreenEvent> {
        val hub = eventHub ?: return emptyList()
        val limit = maxEvents.coerceAtLeast(1)
        val duration = durationMs.coerceAtLeast(0L)
        val collected = mutableListOf<ScreenEvent>()
        val reachedLimit = CompletableDeferred<Unit>()
        val unsubscribe = hub.subscribe { signal ->
            if (!AccessibilityEventHub.matches(signal, kind, packageName, displayId)) return@subscribe
            val full = synchronized(collected) {
                if (collected.size < limit) {
                    collected += ScreenEvent(signal.type, signal.packageName, signal.text)
                }
                collected.size >= limit
            }
            if (full) reachedLimit.complete(Unit)
        }
        try {
            withTimeoutOrNull(duration) { reachedLimit.await() }
        } finally {
            unsubscribe()
        }
        return synchronized(collected) { collected.toList() }
    }

    private fun allowedPackages(obs: Observation): Set<String> =
        obs.windows.map { it.pkg }.filter { it.isNotBlank() }.toSet()

    private fun foregroundWindow(obs: Observation) =
        obs.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: obs.windows.lastOrNull()

    private fun foregroundPkg(obs: Observation): String? = foregroundWindow(obs)?.pkg

    private fun foregroundWindowId(obs: Observation): Int? = foregroundWindow(obs)?.windowId

    companion object {
        private const val CHANGE_PROBE_MS = 120L
        private const val SECOND_FRAME_DELAY_MS = 200L
        private const val POLL_STEP_MS = 50L
        private const val BLACK_LUMA_THRESHOLD = 12
        private const val OCR_FRAME_REUSE_WINDOW_MS = 500L

        internal fun isBlackFrame(grid: FrameGrid): Boolean =
            grid.luma.isNotEmpty() && grid.luma.all { it <= BLACK_LUMA_THRESHOLD }

        internal fun resolveImeTop(
            obs: Observation,
            app: dev.pocketagent.contracts.Bounds,
            originY: Int,
            sy: Double,
        ): Int? = obs.windows
            .filter { it.type == WindowType.INPUT_METHOD }
            .mapNotNull { it.bounds?.top }
            .minOrNull()
            ?.takeIf { it > app.top && it < app.bottom }
            ?.let { ((it - originY) * sy).toInt() }

        fun forService(
            service: dev.pocketagent.m0c.M0cService,
            displayId: Int,
            fallbackPackage: String,
        ): ScreenObservationMedia {
            val ocr by lazy { dev.pocketagent.m0c.display.MlKitOcr() }
            return ScreenObservationMedia(
                composerBox = { frame, obs ->
                    val window = obs.windows.lastOrNull { it.type == WindowType.APPLICATION && it.pkg == "com.tencent.mm" }
                    val app = window?.let { service.observedWindowBounds(displayId, it.windowId) }
                    val bitmap = app?.let { android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size) }
                    if (bitmap == null || app == null) null else try {
                        val sx = if (frame.windowWidth > 0) bitmap.width.toDouble() / frame.windowWidth else 1.0
                        val sy = if (frame.windowHeight > 0) bitmap.height.toDouble() / frame.windowHeight else 1.0
                        val region = dev.pocketagent.contracts.Bounds(((app.left - frame.originX) * sx).toInt(),
                            ((app.top - frame.originY) * sy).toInt(), ((app.right - frame.originX) * sx).toInt(),
                            ((app.bottom - frame.originY) * sy).toInt())
                        val imeTop = resolveImeTop(obs, app, frame.originY, sy)
                        WeChatComposerBox.detect(bitmap.width, bitmap.height, region, imeTop = imeTop, bitmap::getPixel)?.let { box ->
                            dev.pocketagent.contracts.Bounds((box.left / sx).toInt() + frame.originX,
                                (box.top / sy).toInt() + frame.originY, (box.right / sx).toInt() + frame.originX,
                                (box.bottom / sy).toInt() + frame.originY)
                        }
                    } finally { bitmap.recycle() }
                },
                captureFrame = { allowed ->
                    val pkgs = allowed.ifEmpty {
                        service.currentAllowedForCapture().ifEmpty {
                            setOfNotNull(fallbackPackage.takeIf { it.isNotBlank() })
                        }
                    }
                    service.captureScreenFrame(displayId, pkgs)?.let { frame ->
                        CapturedScreenFrame(
                            png = frame.png,
                            originX = frame.originX,
                            originY = frame.originY,
                            windowWidth = frame.windowWidth,
                            windowHeight = frame.windowHeight,
                        )
                    }
                },
                captureWasProtected = { service.lastCaptureWasProtected(displayId) },
                captureWasProtectedFor = { dId, wId -> service.lastCaptureWasProtected(dId, wId) },
                sampleGrid = { png ->
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
                        ?: return@ScreenObservationMedia null
                    try {
                        FrameGrid.sample(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }
                    } finally {
                        bmp.recycle()
                    }
                },
                ocrRead = { png -> ocr.read(png) },
                displaySize = { service.displayWidth() to service.displayHeight() },
                eventHub = service.eventHub,
                contentVersion = { service.currentContentVersion(displayId) },
                displayId = displayId,
                targetPackage = fallbackPackage.takeIf { it.isNotBlank() },
                displayExists = { displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID || service.displayExists(displayId) },
                mainScreenTopPackage = { service.ownerScreenTop()?.substringBefore('/') },
                captureRefusal = { service.taskFrameRefusal(displayId) },
            )
        }
    }
}
