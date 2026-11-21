package dev.pocketagent.engine

/**
 * Whether the accessibility service can be believed yet.
 *
 * Device run (5560, 2026-11-21 02:19): the service had connected 75 seconds earlier and every observation was
 * `source=none windows= chosen=null flags=-1`. `serviceInfo` — the service's own configuration, which the
 * platform hands over — was null on that instance, and `windows` is empty without it.
 *
 * The three states exist because the two failures need different answers. "Not connected" is the owner's to fix
 * (turn accessibility on) and ends the run with a sentence they can act on. "Connected but the configuration has
 * not arrived" is a moment: it resolves on its own, and reporting an unreadable screen during it is a lie.
 */
object ServiceReadiness {

    enum class State {
        /** Connected, configuration present: reads are meaningful. */
        READY,

        /** Connected, but the platform has not handed over the service configuration yet. Wait, do not report. */
        WAITING_FOR_CONFIG,

        /** Not connected at all: no read is possible and none will become possible without the owner. */
        UNREADABLE,
    }

    fun of(connected: Boolean, hasServiceInfo: Boolean): State = when {
        !connected -> State.UNREADABLE
        !hasServiceInfo -> State.WAITING_FOR_CONFIG
        else -> State.READY
    }

    /**
     * The flags to report in a diagnostic line.
     *
     * `-1` means "there is no configuration to ask", which reads differently from `0` ("the platform reported no
     * flags"). The difference mattered: the log line that started this investigation said `flags=-1`, and the
     * first reading of it was "the service was configured wrong" rather than "the configuration was not there".
     */
    fun flags(hasServiceInfo: Boolean, reported: Int): Int = if (hasServiceInfo) reported else -1
}
