package dev.pocketagent.m0c.display

/** The age of a usable pixel observation when it leaves the capture layer. */
internal const val MAX_ACTION_FRAME_AGE_MS = 2_000L

/** A stale helper cache can still be replaced by an independently timestamped platform capture. */
internal suspend fun captureVirtualFrame(
    still: suspend () -> ByteArray?,
    refusal: () -> String,
    verifiedWindow: suspend () -> CapturedFrame?,
): CapturedFrame? {
    val bytes = still()
    if (bytes != null) return CapturedFrame(png = bytes, originX = 0, originY = 0, windowId = 0)
    return if (refusal() == "vd_frame_stale") verifiedWindow() else null
}

internal fun freshWindowTimestamp(at: Long, requestedAt: Long, now: Long): Boolean =
    at in requestedAt..now && now - at <= MAX_ACTION_FRAME_AGE_MS
