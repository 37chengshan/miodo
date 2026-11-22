package dev.pocketagent.secrets

/**
 * M09: two kinds of credential, two types.
 *
 * The plotter and the speech engines read different slots of [SecretStore], and a mistake that put the speech
 * key into a planning or vision request would be a silent leak — the request would simply be authorised with the
 * wrong key, and the first sign of it would be a bill or a rejected call. So the slots are types:
 *
 *  - [PlannerCredential] can only be made inside this module, and only from the chat slot
 *    ([ModelKeys.planner]); a planning, vision or connection-test client takes one and nothing else;
 *  - [SpeechCredential] is what the recorder and the speaker use, made by `VoiceKeys` from the `asr` slot.
 *
 * Neither type prints its value: `toString` is masked, so a log line that prints a credential prints `***` and
 * not the key. That is not the isolation itself (the types are), but it is the second half of it.
 */
@JvmInline
value class PlannerCredential internal constructor(val value: String) {
    override fun toString(): String = "PlannerCredential(***)"
}

/** A speech key: the `asr` slot, or the documented DeepSeek reuse of the chat slot. Never for a plan. */
@JvmInline
value class SpeechCredential(val value: String) {
    override fun toString(): String = "SpeechCredential(***)"
}

/**
 * The only place a [PlannerCredential] is made.
 *
 * It reads the chat slot and nothing else. `VoiceKeys` reads the `asr` slot (and, for DeepSeek speech, the chat
 * slot as the settings page documents); that is a [SpeechCredential] and cannot be passed to anything that takes
 * a [PlannerCredential].
 */
object ModelKeys {

    /** The planning/vision credential, or null when the chat slot has no usable value. */
    fun planner(secrets: SecretStore): PlannerCredential? =
        when (val state = secrets.state(SecretStore.LLM)) {
            is SecretState.Readable -> state.value.takeIf { it.isNotBlank() }?.let(::PlannerCredential)
            SecretState.Absent, SecretState.Unreadable -> null
        }
}
