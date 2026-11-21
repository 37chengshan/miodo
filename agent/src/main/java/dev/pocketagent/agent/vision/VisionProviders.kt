package dev.pocketagent.agent.vision

import dev.pocketagent.model.ProviderList
import dev.pocketagent.model.ProviderProfile

/**
 * W1e: which configured provider can actually be asked about a picture, and what to say when none can.
 *
 * The failure this prevents is specific: sending an image to a text-only model does not come back as "this model
 * cannot see", it comes back as a protocol error — `Malformed`, or worse a 400 with a body nobody reads. The owner
 * then sees a model failure with no useful next step, when the real answer is "your provider cannot look at
 * screenshots".
 *
 * The capability is a **declared fact on the profile** (`ProviderProfile.vision`), not something discovered: probing
 * it costs a real call with a real image, and the answer is needed *before* deciding whether to offer the feature.
 */
object VisionProviders {

    /** Why no picture can be sent, in terms the owner can act on. */
    enum class Unavailable {
        /** Every configured provider is text-only: the fix is to add a provider that can see. */
        NO_VISION_PROVIDER,

        /** No provider is configured at all. */
        NO_PROVIDER,

        /**
         * The chosen provider declares it can see, but its key is not readable right now.
         *
         * Its own answer because the next step is the owner's: re-enter the key. Reporting this as
         * `NO_PROVIDER` would send them looking for a provider that is already listed.
         */
        NO_KEY,
    }

    /** The profile to ask, or why none can be. */
    sealed interface Choice {
        data class Use(val profile: ProviderProfile) : Choice
        data class None(val reason: Unavailable) : Choice
    }

    /**
     * Picks a provider that can look at a picture.
     *
     * Preference order is the owner's own list order, so "the one at the top that can see" is the answer — the same
     * rule as the failover, which means a list reordered for one purpose is not silently reordered for the other.
     * The primary is preferred over the fallbacks when both can see, because that is what "primary" means.
     */
    fun choose(list: ProviderList): Choice {
        val capable = list.profiles.filter { it.vision }
        capable.firstOrNull()?.let { return Choice.Use(it) }
        return Choice.None(
            if (list.profiles.isEmpty()) Unavailable.NO_PROVIDER else Unavailable.NO_VISION_PROVIDER,
        )
    }

    /**
     * Whether an error from a request that carried an image means "this provider cannot see".
     *
     * A 400 or a `Malformed` on an image request is the shape both text-only providers and image-size limits take, so
     * it is *not* proof on its own — the caller uses [choose] first, and this only catches the case where a declared
     * capability turns out to be wrong. Named separately so the attribution stays visible: attributing a real
     * malformed response to "cannot see" is how a genuine bug hides.
     */
    fun looksLikeNoVisionSupport(t: Throwable): Boolean = when (t) {
        is dev.pocketagent.llm.LlmError.Http -> t.code == 400 || t.code == 422
        is dev.pocketagent.llm.LlmError.Malformed -> true
        else -> false
    }
}
