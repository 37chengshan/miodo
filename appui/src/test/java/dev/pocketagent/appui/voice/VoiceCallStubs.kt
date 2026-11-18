package dev.pocketagent.appui.voice

/**
 * The seams a service test installs before starting it.
 *
 * Both exist because the real ones cannot be faked inside a JVM: Robolectric's granted-permission
 * table is process-global and irreversible, and no test can make Android deliver a real phone call.
 * One place, so a test never has to remember the pair.
 */
internal object VoiceCallStubs {

    /** A [SystemSignals] the test drives; harmless when the test does not touch it. */
    fun signals(): SystemSignals = object : SystemSignals {
        private var listener: ((MicEvent) -> Unit)? = null
        override val registered: Boolean get() = listener != null
        override fun register(listener: (MicEvent) -> Unit) {
            this.listener = listener
        }
        override fun unregister() {
            listener = null
        }
    }

    /** Grants the microphone, which is what every test that starts a call assumes. */
    fun permissions(): VoiceCallService.CallPermissions = object : VoiceCallService.CallPermissions {
        override fun hasMicrophone(context: android.content.Context): Boolean = true
    }
}
