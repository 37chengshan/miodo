package dev.pocketagent.m0c.display

/** The age of a usable pixel observation when it leaves the capture layer. */
internal const val MAX_ACTION_FRAME_AGE_MS = 2_000L

private val NON_FALLBACK_STILL_REFUSALS = setOf(
    "vd_frame_stale",
    "no_lease_for_display",
    "stale_lease_binding",
    "no_task_device",
    "no_live_lease",
    "not_usable",
    "no_session",
)

/**
 * Virtual-display capture policy:
 * - When `still()` already proved `vd_frame_stale`, never fall back to `takeScreenshotOfWindow` (whose platform
 *   `ScreenshotResult.timestamp` reflects IPC composition time rather than when the app rendered its buffer, which
 *   would leak frozen cached surfaces and overwrite `vd_frame_stale`).
 * - When the lease/session itself is gone, return null directly and keep that refusal.
 * - Only transient inline transport/encode failures fall back to a verified window capture, keeping its own refusal.
 */
internal suspend fun captureVirtualFrame(
    still: suspend () -> ByteArray?,
    refusal: () -> String,
    verifiedWindow: suspend () -> CapturedFrame?,
): CapturedFrame? {
    val bytes = still()
    if (bytes != null) return CapturedFrame(png = bytes, originX = 0, originY = 0, windowId = 0)
    return if (refusal() in NON_FALLBACK_STILL_REFUSALS) null else verifiedWindow()
}

/**
 * Computes `(wakeCutoffMs, staticFloorAtMs)` for a fresh virtual-display still request.
 *
 * `wakeCutoffMs` asks the helper to rebind its surface if no buffer arrived in the last [MAX_ACTION_FRAME_AGE_MS]
 * (or since [lastMutationAtMs], whichever is newer). When a static screen has not been mutated since its last
 * verified frame (`capturedAt >= staticFloorAtMs`), that post-mutation static frame remains valid if the compositor
 * had no dirty layer to emit on rebind.
 */
internal fun freshCaptureBounds(nowMs: Long, lastMutationAtMs: Long? = null): Pair<Long, Long?> {
    val rollingCutoff = (nowMs - MAX_ACTION_FRAME_AGE_MS).coerceAtLeast(0L)
    val floor = lastMutationAtMs?.takeIf { it > 0L }?.coerceAtMost(nowMs.coerceAtLeast(0L))
    return maxOf(rollingCutoff, floor ?: 0L) to floor
}

internal fun freshWindowTimestamp(at: Long, requestedAt: Long, now: Long): Boolean =
    at in requestedAt..now && now - at <= MAX_ACTION_FRAME_AGE_MS
