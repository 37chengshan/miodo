package dev.pocketagent.appui.voice

/**
 * Why a call stopped capturing, or that it should keep going.
 *
 * The rules of VOICE-CHAT §3 as data: each one is a fact about the phone, and [MicPolicy] says what
 * that fact means. Keeping them out of the service is what makes them testable without a device — a
 * service is the one place where "does the mic stop when the screen locks" becomes a manual test.
 */
sealed interface MicEvent {
    /** The panel is showing the system unlock: a human is confirming a send on screen. */
    data object Verifying : MicEvent

    /** The screen locked, or the keyguard came up. */
    data object ScreenLocked : MicEvent

    /** The unlock finished or the screen is back. */
    data object ScreenUnlocked : MicEvent

    /** A call is arriving or in progress: nothing else may hold the microphone. */
    data object PhoneCall : MicEvent

    /** The audio route changed (headphones in or out, Bluetooth connected). */
    data class RouteChanged(val route: Route) : MicEvent

    /** The microphone permission was revoked. */
    data object PermissionRevoked : MicEvent

    /** The conversation ended on its own or by request. */
    data object Ended : MicEvent

    /** The app went to the background *without* a call: the panel is gone. */
    data object AppLeft : MicEvent
}

/** Where the app's audio is going, as far as the microphone policy cares. */
enum class Route {
    /** The phone's own speaker and microphone: echo is a real risk, but capturing is allowed. */
    Speaker,

    /** A headset: the natural route for a demo, and the one with the least echo. */
    Headset,
}

/**
 * What the microphone policy says to do.
 *
 * [Pause] and [End] are different promises. Pause keeps the service and the conversation alive so the
 * next frame resumes instantly; End tears the call down because continuing is wrong (a phone call, a
 * revoked permission).
 */
sealed interface MicDecision {
    /** Keep capturing. */
    data object Listen : MicDecision

    /** Stop delivering frames; keep the service and the conversation. */
    data class Pause(val reason: String) : MicDecision

    /** End the call: release the microphone and stop the service. */
    data class End(val reason: String) : MicDecision
}

/**
 * The stop-capturing rules.
 *
 * | event                       | decision                                    |
 * |-----------------------------|---------------------------------------------|
 * | Verifying / ScreenLocked    | Pause — a human is on screen                |
 * | ScreenUnlocked              | Listen (resume)                             |
 * | PhoneCall                   | End — the phone owns the microphone         |
 * | RouteChanged                | Pause, and resume after the new route settles|
 * | PermissionRevoked           | End — there is nothing left to capture with |
 * | Ended                       | End                                         |
 * | AppLeft                     | Listen — a call in the background is the point |
 *
 * Why a route change pauses rather than ends: Android tears down and reopens the audio path, so the
 * frames that arrive during the switch are from the *old* route and the AEC state no longer describes
 * them. Pausing for a moment and resuming on the new route is what keeps a barge-in from firing on
 * echo that no longer exists.
 */
object MicPolicy {

    /** How long a route change keeps capturing paused, in frames' worth of time. */
    const val ROUTE_SETTLE_MS = 250L

    fun decide(event: MicEvent): MicDecision = when (event) {
        MicEvent.Verifying ->
            MicDecision.Pause("系统认证中：屏幕上有人在确认")

        MicEvent.ScreenLocked ->
            MicDecision.Pause("屏幕已锁定")

        MicEvent.ScreenUnlocked ->
            MicDecision.Listen

        MicEvent.PhoneCall ->
            MicDecision.End("来电：手机要独占麦克风")

        is MicEvent.RouteChanged ->
            MicDecision.Pause("音频路由切到${if (event.route == Route.Headset) "耳机" else "扬声器"}")

        MicEvent.PermissionRevoked ->
            MicDecision.End("录音权限已被撤销")

        MicEvent.Ended ->
            MicDecision.End("对话已结束")

        MicEvent.AppLeft ->
            // The whole reason the call is a foreground service: the user is in M0 Inbox, not here.
            MicDecision.Listen
    }

    /**
     * Whether [decision] means the service must stop capturing *right now* — the same question the
     * service asks its controller, named so a caller cannot get the polarity wrong.
     */
    fun stops(decision: MicDecision): Boolean = decision !is MicDecision.Listen

    /** Whether [decision] ends the call, which is a different thing from a pause. */
    fun ends(decision: MicDecision): Boolean = decision is MicDecision.End
}
