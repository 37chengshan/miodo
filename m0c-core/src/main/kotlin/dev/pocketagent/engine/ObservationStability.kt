package dev.pocketagent.engine

/**
 * K10/K04 guard: an observation is admissible only after the same geometry
 * signature and the same live content version were seen [requiredSamples] times
 * and the window root is fully on screen.
 */
class ObservationStability(private val requiredSamples: Int = 3) {
    private var signature: String? = null
    private var version: Long = -1L
    private var geometrySamples = 0
    private var versionSamples = 0

    fun observe(signature: String, version: Long, rootOnScreen: Boolean): Boolean {
        if (version == this.version) versionSamples++ else {
            this.version = version
            versionSamples = 1
        }
        if (signature == this.signature) geometrySamples++ else {
            this.signature = signature
            geometrySamples = 1
        }
        return rootOnScreen && geometrySamples >= requiredSamples && versionSamples >= requiredSamples
    }
}
