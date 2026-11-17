package dev.pocketagent.engine

/** Service-wide single-flight permit: one admitted effectful primitive at a time. */
class ServiceFlight {
    private val lock = Any()
    private var active: String? = null

    fun tryAcquire(permitId: String): Boolean =
        synchronized(lock) {
            if (active != null) return false
            active = permitId
            true
        }

    /** Releases only the permit that actually owns the slot. */
    fun release(permitId: String): Boolean =
        synchronized(lock) {
            if (active != permitId) return false
            active = null
            true
        }

    fun activePermit(): String? = synchronized(lock) { active }
}
