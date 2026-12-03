package dev.pocketagent.agent

import dev.pocketagent.sysintent.Refusal

/**
 * M11: the sentence for one system-intent refusal.
 *
 * The device and engine layers answer in codes ([Refusal]) because they run without Android resources; this is the
 * one place that turns a code into copy the owner reads. One key per code on purpose: the seven are seven different
 * next steps ("do it on the screen", "this phone's clock is not the system one", "the model asked for 25:00"), and a
 * single sentence for all of them would blur exactly the distinction the codes exist to keep.
 *
 * The UI does not need to know what an intent is: a refusal arrives as `ActionResult.reason` (whose name is
 * [Refusal.wire]), and this maps it back for the card.
 */
object IntentCopy {

    /** The sentence for [code]. Total: every refusal has words, which is what the copy test holds. */
    fun key(code: Refusal): TextKey = when (code) {
        Refusal.NoHandler -> TextKey.IntentNoHandler
        Refusal.ThirdPartyHandler -> TextKey.IntentThirdPartyHandler
        Refusal.WorkProfile -> TextKey.IntentWorkProfile
        Refusal.NotApproved -> TextKey.IntentNotApproved
        Refusal.InvalidExtras -> TextKey.IntentInvalidExtras
        Refusal.AlarmDate -> TextKey.IntentAlarmDate
        Refusal.AlarmDateWithDays -> TextKey.IntentAlarmDateWithDays
        Refusal.AlarmTimeInPast -> TextKey.IntentAlarmTimeInPast
        Refusal.AlarmDateRequiresUi -> TextKey.IntentAlarmDateRequiresUi
        Refusal.LaunchFailed -> TextKey.IntentLaunchFailed
        Refusal.NotSupported -> TextKey.IntentNotSupported
    }

    /** The refusal a wire name stands for, or null when the name is not one (a failure from elsewhere). */
    fun refusalOf(wire: String?): Refusal? = Refusal.entries.firstOrNull { it.wire == wire }
}
