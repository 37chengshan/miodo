package dev.pocketagent.agent

import android.content.Context

/** The app's own language (per-app locale first, then the system's): what the owner reads the app in. */
fun appLanguage(context: Context): String {
    val locales = runCatching { context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
    return if (locales != null && !locales.isEmpty) locales[0].language else context.resources.configuration.locales[0].language
}

/**
 * Production [Texts]: one Android string resource per key.
 *
 * The mapping is exhaustive by construction (a `when` on the enum with no `else`), so adding a key without a
 * resource is a compile error, not a runtime blank.
 */
class ResourcesTexts(private val context: Context) : Texts {

    override fun text(key: TextKey, vararg args: Any?): String =
        localized().getString(resourceId(key), *args)

    @Volatile private var cached: Pair<String, Context>? = null

    /**
     * The context in the app's own language.
     *
     * The session holds the application context, whose resources follow the *system* locale — not the per-app
     * language the owner picked (Android 13+ app languages). On the 5560 emulator (system en, app zh-CN) every
     * engine reply came out in English while the rest of the UI was Chinese (2026-11-21, a rename receipt).
     */
    private fun localized(): Context {
        val locales = runCatching { context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
        if (locales == null || locales.isEmpty) return context
        val tag = locales.toLanguageTags()
        cached?.let { (t, c) -> if (t == tag) return c }
        val config = android.content.res.Configuration(context.resources.configuration).apply { setLocales(locales) }
        return context.createConfigurationContext(config).also { cached = tag to it }
    }

    /** A key's resource name is its enum name prefixed `agent_` (see agent/src/main/res/values and values-en). */
    private fun resourceId(key: TextKey): Int = when (key) {
        TextKey.UnsupportedPkg -> R.string.agent_unsupported_pkg
        TextKey.LoopNotReady -> R.string.agent_loop_not_ready
        TextKey.PlanReadyApp -> R.string.agent_plan_ready_app
        TextKey.LoopDone -> R.string.agent_loop_done
        TextKey.VerdictVerified -> R.string.agent_verdict_verified
        TextKey.VerdictUnverified -> R.string.agent_verdict_unverified
        TextKey.CalendarHandedOver -> R.string.agent_calendar_handed_over
        TextKey.LoopAsk -> R.string.agent_loop_ask
        TextKey.LoopHandedBack -> R.string.agent_loop_handed_back
        TextKey.LoopLaunchRefused -> R.string.agent_loop_launch_refused
        TextKey.VirtualFellBack -> R.string.agent_virtual_fell_back
        TextKey.VirtualFallbackAsk -> R.string.agent_virtual_fallback_ask
        TextKey.VirtualFallbackDeclined -> R.string.agent_virtual_fallback_declined
        TextKey.VirtualFallbackUnanswered -> R.string.agent_virtual_fallback_unanswered
        TextKey.VirtualUnavailable -> R.string.agent_virtual_unavailable
        TextKey.ReasonModelFailed -> R.string.agent_reason_model_failed
        TextKey.ReasonStepBudget -> R.string.agent_reason_step_budget
        TextKey.ReasonLoopGaveUp -> R.string.agent_reason_loop_gave_up
        TextKey.ReasonTurns -> R.string.agent_reason_turns
        TextKey.ReasonTime -> R.string.agent_reason_time
        TextKey.ReasonStranded -> R.string.agent_reason_stranded
        TextKey.ReasonStalled -> R.string.agent_reason_stalled
        TextKey.PopupClosed -> R.string.agent_popup_closed
        TextKey.ReasonEngine -> R.string.agent_reason_engine
        TextKey.ReasonInternal -> R.string.agent_reason_internal
        TextKey.ReasonUncertain -> R.string.agent_reason_uncertain
        TextKey.ReasonNoView -> R.string.agent_reason_no_view
        TextKey.ReasonDisplayLost -> R.string.agent_reason_display_lost
        TextKey.LaunchBlockedBySystem -> R.string.agent_launch_blocked_by_system
        TextKey.ReasonAppClosed -> R.string.agent_reason_app_closed
        TextKey.ReasonAppLaunchFailed -> R.string.agent_reason_app_launch_failed
        TextKey.ReasonEmptyTree -> R.string.agent_reason_empty_tree
        TextKey.ReasonWeChatTree -> R.string.agent_reason_we_chat_tree
        TextKey.ReasonVirtualFrameStale -> R.string.agent_reason_virtual_frame_stale
        TextKey.LaunchLandingUnverified -> R.string.agent_launch_landing_unverified
        TextKey.ReasonOwnerSkipped -> R.string.agent_reason_owner_skipped
        TextKey.ReasonOwnerTimeout -> R.string.agent_reason_owner_timeout
        TextKey.ConfirmAsk -> R.string.agent_confirm_ask
        TextKey.ConfirmAskYes -> R.string.agent_confirm_ask_yes
        TextKey.ConfirmAskNo -> R.string.agent_confirm_ask_no
        TextKey.ReasonOtherApp -> R.string.agent_reason_other_app
        TextKey.ReasonStuckMechanical -> R.string.agent_reason_stuck_mechanical
        TextKey.OwnerBlockedForeground -> R.string.agent_owner_blocked_foreground
        TextKey.OwnerBlockedUnobservable -> R.string.agent_owner_blocked_unobservable
        TextKey.OwnerBlockedChanged -> R.string.agent_owner_blocked_changed
        TextKey.OwnerBlockedOther -> R.string.agent_owner_blocked_other
        TextKey.ReasonDeclined -> R.string.agent_reason_declined
        TextKey.ReasonNoLock -> R.string.agent_reason_no_lock
        TextKey.ReasonLocked -> R.string.agent_reason_locked
        TextKey.ReasonModelKey -> R.string.agent_reason_model_key
        TextKey.ReasonModelCredit -> R.string.agent_reason_model_credit
        TextKey.ReasonModelRate -> R.string.agent_reason_model_rate
        TextKey.ReasonModelServer -> R.string.agent_reason_model_server
        TextKey.ReasonModelUnreachable -> R.string.agent_reason_model_unreachable
        TextKey.ReasonModelReply -> R.string.agent_reason_model_reply
        TextKey.ReasonModelNoAction -> R.string.agent_reason_model_no_action
        TextKey.ReasonProtectedScreen -> R.string.agent_reason_protected_screen
        TextKey.ReasonEscapedToMain -> R.string.agent_reason_escaped_to_main
        TextKey.OpenModelAndKey -> R.string.agent_open_model_and_key
        TextKey.CardModelKeyShort -> R.string.agent_card_model_key_short
        TextKey.CardModelCreditShort -> R.string.agent_card_model_credit_short
        TextKey.CardModelRateShort -> R.string.agent_card_model_rate_short
        TextKey.CardModelServerShort -> R.string.agent_card_model_server_short
        TextKey.CardModelUnreachableShort -> R.string.agent_card_model_unreachable_short
        TextKey.CardModelReplyShort -> R.string.agent_card_model_reply_short
        TextKey.CardModelNoActionShort -> R.string.agent_card_model_no_action_short
        TextKey.LoopStopped -> R.string.agent_loop_stopped
        TextKey.MuteFailed -> R.string.agent_mute_failed
        TextKey.IntentNoHandler -> R.string.agent_intent_no_handler
        TextKey.IntentThirdPartyHandler -> R.string.agent_intent_third_party_handler
        TextKey.IntentWorkProfile -> R.string.agent_intent_work_profile
        TextKey.IntentNotApproved -> R.string.agent_intent_not_approved
        TextKey.IntentInvalidExtras -> R.string.agent_intent_invalid_extras
        TextKey.IntentAlarmDate -> R.string.agent_intent_alarm_date
        TextKey.IntentAlarmDateWithDays -> R.string.agent_intent_alarm_date_with_days
        TextKey.IntentAlarmTimeInPast -> R.string.agent_intent_alarm_time_in_past
        TextKey.IntentAlarmDateRequiresUi -> R.string.agent_intent_alarm_date_requires_ui
        TextKey.AlarmDetailsRequired -> R.string.agent_alarm_details_required
        TextKey.AlarmDateManual -> R.string.agent_alarm_date_manual
        TextKey.AlarmTomorrowTryLater -> R.string.agent_alarm_tomorrow_try_later
        TextKey.AlarmLocalVerified -> R.string.agent_alarm_local_verified
        TextKey.AlarmLocalVerifiedWithLabel -> R.string.agent_alarm_local_verified_with_label
        TextKey.AlarmLocalUnconfirmed -> R.string.agent_alarm_local_unconfirmed
        TextKey.AlarmLocalSubmittedUnconfirmed -> R.string.agent_alarm_local_submitted_unconfirmed
        TextKey.PhoneAutoRotateOn -> R.string.agent_phone_auto_rotate_on
        TextKey.PhoneAutoRotateOff -> R.string.agent_phone_auto_rotate_off
        TextKey.IntentLaunchFailed -> R.string.agent_intent_launch_failed
        TextKey.IntentNotSupported -> R.string.agent_intent_not_supported
        TextKey.AccessibilityOff -> R.string.agent_accessibility_off
        TextKey.AccessibilityRepaired -> R.string.agent_accessibility_repaired
        TextKey.AccessibilityRepairFailed -> R.string.agent_accessibility_repair_failed
        TextKey.AccessibilityNoChannel -> R.string.agent_accessibility_no_channel
        TextKey.StepTapped -> R.string.agent_step_tapped
        TextKey.StepTyped -> R.string.agent_step_typed
        TextKey.StepScrolled -> R.string.agent_step_scrolled
        TextKey.StepWentBack -> R.string.agent_step_went_back
        TextKey.StepTappedSpot -> R.string.agent_step_tapped_spot
        TextKey.StepTypedText -> R.string.agent_step_typed_text
        TextKey.StepHeld -> R.string.agent_step_held
        TextKey.StepHeldSpot -> R.string.agent_step_held_spot
        TextKey.StepPressedKey -> R.string.agent_step_pressed_key
        TextKey.StepSetAlarm -> R.string.agent_step_set_alarm
        TextKey.StepSetTimer -> R.string.agent_step_set_timer
        TextKey.StepAddEvent -> R.string.agent_step_add_event
        TextKey.StepOpenSettings -> R.string.agent_step_open_settings
        TextKey.StepTappedText -> R.string.agent_step_tapped_text
        TextKey.StepOpenedApp -> R.string.agent_step_opened_app
        TextKey.StepScrolledTo -> R.string.agent_step_scrolled_to
        TextKey.StepWaitedFor -> R.string.agent_step_waited_for
        TextKey.StepWaitedGone -> R.string.agent_step_waited_gone
        TextKey.RefusalNotInstalled -> R.string.agent_refusal_not_installed
        TextKey.RefusalNoLauncher -> R.string.agent_refusal_no_launcher
        TextKey.RefusalBlocked -> R.string.agent_refusal_blocked
        TextKey.Busy -> R.string.agent_busy
        TextKey.RetryWhileBusy -> R.string.agent_retry_while_busy
        TextKey.RetryNotYours -> R.string.agent_retry_not_yours
        TextKey.RetryBlank -> R.string.agent_retry_blank
        TextKey.PlannerUnconfigured -> R.string.agent_planner_unconfigured
        TextKey.PlannerNetwork -> R.string.agent_planner_network
        TextKey.PlannerAuth -> R.string.agent_planner_auth
        TextKey.PlannerParse -> R.string.agent_planner_parse
        TextKey.PlannerRateLimited -> R.string.agent_planner_rate_limited
        TextKey.PlannerNoCredit -> R.string.agent_planner_no_credit
        TextKey.AttachmentVision -> R.string.agent_attachment_vision
        TextKey.EngineUnreachable -> R.string.agent_engine_unreachable
        TextKey.BlockedApp -> R.string.agent_blocked_app
        TextKey.Rejected -> R.string.agent_rejected
        TextKey.CommandNotDelivered -> R.string.agent_command_not_delivered
        TextKey.TargetLaunchBlocked -> R.string.agent_target_launch_blocked
        TextKey.PlanReady -> R.string.agent_plan_ready
        TextKey.NotSent -> R.string.agent_not_sent
        TextKey.TerminalSent -> R.string.agent_terminal_sent
        TextKey.TerminalStoppedNotDispatched -> R.string.agent_terminal_stopped_not_dispatched
        TextKey.TerminalStoppedUnknown -> R.string.agent_terminal_stopped_unknown
        TextKey.TerminalNeedsYouNotDispatched -> R.string.agent_terminal_needs_you_not_dispatched
        TextKey.TerminalNeedsYouUnknown -> R.string.agent_terminal_needs_you_unknown
        TextKey.TerminalFailed -> R.string.agent_terminal_failed
        TextKey.TerminalUnknown -> R.string.agent_terminal_unknown
        TextKey.TerminalBodyEqualsHint -> R.string.agent_terminal_body_equals_hint
        TextKey.TriggerQueued -> R.string.agent_trigger_queued
        TextKey.TriggerAlarmTitle -> R.string.agent_trigger_alarm_title
        TextKey.TriggerAlarmBody -> R.string.agent_trigger_alarm_body
        TextKey.TriggerNotificationsOff -> R.string.agent_trigger_notifications_off
        TextKey.CrossAppInserted -> R.string.agent_cross_app_inserted
        TextKey.CrossAppUnavailable -> R.string.agent_cross_app_unavailable
        TextKey.CrossAppRequiresVirtual -> R.string.agent_cross_app_requires_virtual
        TextKey.CrossAppStageUnverified -> R.string.agent_cross_app_stage_unverified
        TextKey.ApprovalTimedOut -> R.string.agent_approval_timed_out
        TextKey.SendDelivered -> R.string.agent_send_delivered
        TextKey.SendUnknown -> R.string.agent_send_unknown
        TextKey.SendNotSent -> R.string.agent_send_not_sent
        TextKey.SendUnconfirmed -> R.string.agent_send_unconfirmed
        TextKey.SendRecoveryPending -> R.string.agent_send_recovery_pending
        TextKey.SendRecoveryConfirmed -> R.string.agent_send_recovery_confirmed
        TextKey.SendRecoveryNotSent -> R.string.agent_send_recovery_not_sent
        TextKey.SendRecoveryUnknown -> R.string.agent_send_recovery_unknown
        TextKey.SendReviewOwnerOnly -> R.string.agent_send_review_owner_only
        TextKey.SendReviewUnavailable -> R.string.agent_send_review_unavailable
        TextKey.SendReviewPrompt -> R.string.agent_send_review_prompt
        TextKey.SendReviewSaved -> R.string.agent_send_review_saved
        TextKey.SendReviewKept -> R.string.agent_send_review_kept
        TextKey.AttachmentProblem -> R.string.agent_attachment_problem
        TextKey.SendRefusedWrongApp -> R.string.agent_send_refused_wrong_app
        TextKey.SendRefusedWrongConversation -> R.string.agent_send_refused_wrong_conversation
        TextKey.SendRefusedBodyChanged -> R.string.agent_send_refused_body_changed
        TextKey.SendRefusedStale -> R.string.agent_send_refused_stale
        TextKey.SendRefusedUnreadable -> R.string.agent_send_refused_unreadable
        TextKey.SendRefusedNotApproved -> R.string.agent_send_refused_not_approved
        TextKey.SendRefusedAmbiguousConversation -> R.string.agent_send_refused_ambiguous_conversation
        TextKey.SendRefusedAlreadyPending -> R.string.agent_send_refused_already_pending
        TextKey.SendRefusedLedgerUnavailable -> R.string.agent_send_refused_ledger_unavailable
        TextKey.SendRefusedUnrecognisedControl -> R.string.agent_send_refused_unrecognised_control
        TextKey.SendRefusedWeChatUnreadable -> R.string.agent_send_refused_we_chat_unreadable
        TextKey.TriggerReminderTitle -> R.string.agent_trigger_reminder_title
        TextKey.TriggerNotStarted -> R.string.agent_trigger_not_started
        TextKey.TriggerFinished -> R.string.agent_trigger_finished
        TextKey.ScheduleOnce -> R.string.agent_schedule_once
        TextKey.ScheduleInterval -> R.string.agent_schedule_interval
        TextKey.ScheduleDaily -> R.string.agent_schedule_daily
        TextKey.ScheduleWeekly -> R.string.agent_schedule_weekly
        TextKey.ScheduleReminderOnce -> R.string.agent_schedule_reminder_once
        TextKey.ScheduleReminderInterval -> R.string.agent_schedule_reminder_interval
        TextKey.ScheduleReminderDaily -> R.string.agent_schedule_reminder_daily
        TextKey.ScheduleReminderWeekly -> R.string.agent_schedule_reminder_weekly
        TextKey.ScheduleConditionEachTime -> R.string.agent_schedule_condition_each_time
        TextKey.ScheduleConditionOnChange -> R.string.agent_schedule_condition_on_change
        TextKey.ScheduleAlarmLate -> R.string.agent_schedule_alarm_late
        TextKey.ScheduleTomorrow -> R.string.agent_schedule_tomorrow
        TextKey.ScheduleInMinutes -> R.string.agent_schedule_in_minutes
        TextKey.ScheduleInHours -> R.string.agent_schedule_in_hours
        TextKey.ScheduleNotSaved -> R.string.agent_schedule_not_saved
        TextKey.ScheduleUnknownReason -> R.string.agent_schedule_unknown_reason
        TextKey.ScheduleNeedsTime -> R.string.agent_schedule_needs_time
        TextKey.ScheduleBadTime -> R.string.agent_schedule_bad_time
        TextKey.ScheduleTimePast -> R.string.agent_schedule_time_past
        TextKey.ScheduleBadClock -> R.string.agent_schedule_bad_clock
        TextKey.ScheduleBadWeekdays -> R.string.agent_schedule_bad_weekdays
        TextKey.ScheduleBadInterval -> R.string.agent_schedule_bad_interval
        TextKey.ScheduleBadZone -> R.string.agent_schedule_bad_zone
        TextKey.ScheduleBadCooldown -> R.string.agent_schedule_bad_cooldown
        TextKey.ScheduleEmptyGoal -> R.string.agent_schedule_empty_goal
        TextKey.ScheduleReminderWithCondition -> R.string.agent_schedule_reminder_with_condition
        TextKey.ScheduleTooLong -> R.string.agent_schedule_too_long
        TextKey.OwnerReasonCaptcha -> R.string.agent_owner_reason_captcha
        TextKey.OwnerReasonPayment -> R.string.agent_owner_reason_payment
        TextKey.OwnerReasonLogin -> R.string.agent_owner_reason_login
        TextKey.OwnerReasonCode -> R.string.agent_owner_reason_code
        TextKey.OwnerMoveFailed -> R.string.agent_owner_move_failed
        TextKey.OwnerFinishedAnswer -> R.string.agent_owner_finished_answer
        TextKey.OwnerStillWaiting -> R.string.agent_owner_still_waiting
        TextKey.ResumeAlreadyDone -> R.string.agent_resume_already_done
        TextKey.MemorySaved -> R.string.agent_memory_saved
        TextKey.MemoryUpdated -> R.string.agent_memory_updated
        TextKey.MemoryForgotten -> R.string.agent_memory_forgotten
        TextKey.MemoryNothingToForget -> R.string.agent_memory_nothing_to_forget
        TextKey.MemoryRefused -> R.string.agent_memory_refused
        TextKey.MemoryRefusedPassword -> R.string.agent_memory_refused_password
        TextKey.MemoryRefusedPayment -> R.string.agent_memory_refused_payment
        TextKey.MemoryRefusedApiKey -> R.string.agent_memory_refused_api_key
        TextKey.MemoryRefusedTooLong -> R.string.agent_memory_refused_too_long
        TextKey.MemoryRefusedEmpty -> R.string.agent_memory_refused_empty
        TextKey.MemoryRefusedFull -> R.string.agent_memory_refused_full
        TextKey.MemoryUndoExpired -> R.string.agent_memory_undo_expired
        TextKey.MemoryRestored -> R.string.agent_memory_restored
        TextKey.MemoryCleared -> R.string.agent_memory_cleared
        TextKey.SettingsGetLine -> R.string.agent_settings_get_line
        TextKey.SettingsSetLine -> R.string.agent_settings_set_line
        TextKey.SettingsNeedsOwner -> R.string.agent_settings_needs_owner
        TextKey.SettingsOverlayPermission -> R.string.agent_settings_overlay_permission
        TextKey.SettingsPolicyLocked -> R.string.agent_settings_policy_locked
        TextKey.SettingsLabelAsr -> R.string.agent_settings_label_asr
        TextKey.SettingsLabelTtsVoice -> R.string.agent_settings_label_tts_voice
        TextKey.SettingsLabelTtsFallback -> R.string.agent_settings_label_tts_fallback
        TextKey.SettingsLabelApproval -> R.string.agent_settings_label_approval
        TextKey.SettingsLabelSendPreview -> R.string.agent_settings_label_send_preview
        TextKey.SettingsLabelRunMode -> R.string.agent_settings_label_run_mode
        TextKey.SettingsLabelOverlay -> R.string.agent_settings_label_overlay
        TextKey.SettingsLabelKeepAwake -> R.string.agent_settings_label_keep_awake
        TextKey.SettingsLabelMute -> R.string.agent_settings_label_mute
        TextKey.SettingsLabelRepair -> R.string.agent_settings_label_repair
        TextKey.SettingsLabelModelMain -> R.string.agent_settings_label_model_main
        TextKey.SettingsLabelModelVision -> R.string.agent_settings_label_model_vision
        TextKey.SettingsLabelModelFallback1 -> R.string.agent_settings_label_model_fallback1
        TextKey.SettingsLabelModelFallback2 -> R.string.agent_settings_label_model_fallback2
        TextKey.SettingsLabelModelAutoRefresh -> R.string.agent_settings_label_model_auto_refresh
        TextKey.SettingsModelVisionOff -> R.string.agent_settings_model_vision_off
        TextKey.SettingsModelVisionMain -> R.string.agent_settings_model_vision_main
        TextKey.SettingsLabelReasoning -> R.string.agent_settings_label_reasoning
        TextKey.SettingsReasoningAuto -> R.string.agent_settings_reasoning_auto
        TextKey.SettingsUsageLine -> R.string.agent_settings_usage_line
        TextKey.SettingsUsageTop -> R.string.agent_settings_usage_top
        TextKey.SettingsAsrCloudLine -> R.string.agent_settings_asr_cloud_line
        TextKey.SettingsTtsVoiceLine -> R.string.agent_settings_tts_voice_line
        TextKey.SettingsRunModeVirtualLine -> R.string.agent_settings_run_mode_virtual_line
        TextKey.SettingsKeepAwakeOn -> R.string.agent_settings_keep_awake_on
        TextKey.SettingsMuteOn -> R.string.agent_settings_mute_on
        TextKey.SettingsRepairAskFirstLine -> R.string.agent_settings_repair_ask_first_line
        TextKey.SettingsValueOn -> R.string.agent_settings_value_on
        TextKey.SettingsValueOff -> R.string.agent_settings_value_off
        TextKey.SettingsAsrAuto -> R.string.agent_settings_asr_auto
        TextKey.SettingsAsrOffline -> R.string.agent_settings_asr_offline
        TextKey.SettingsAsrCloud -> R.string.agent_settings_asr_cloud
        TextKey.SettingsApprovalEvery -> R.string.agent_settings_approval_every
        TextKey.SettingsApprovalHandsOff -> R.string.agent_settings_approval_hands_off
        TextKey.SettingsRunAuto -> R.string.agent_settings_run_auto
        TextKey.SettingsRunVirtual -> R.string.agent_settings_run_virtual
        TextKey.SettingsRunForeground -> R.string.agent_settings_run_foreground
        TextKey.SettingsRepairAskFirst -> R.string.agent_settings_repair_ask_first
        TextKey.SettingsRepairAllowed -> R.string.agent_settings_repair_allowed
        TextKey.SettingsAgentNameSet -> R.string.agent_settings_agent_name_set
        TextKey.SettingsAgentNameCleared -> R.string.agent_settings_agent_name_cleared
        TextKey.SettingsOwnerNameSet -> R.string.agent_settings_owner_name_set
        TextKey.SettingsOwnerNameCleared -> R.string.agent_settings_owner_name_cleared
        TextKey.SettingsThemeSet -> R.string.agent_settings_theme_set
        TextKey.SettingsFpsSet -> R.string.agent_settings_fps_set
        TextKey.SettingsDelightOn -> R.string.agent_settings_delight_on
        TextKey.SettingsDelightOff -> R.string.agent_settings_delight_off
        TextKey.SettingsFailed -> R.string.agent_settings_failed
        TextKey.SettingsOpen -> R.string.agent_settings_open
        TextKey.SettingsUnclear -> R.string.agent_settings_unclear
        TextKey.SettingsNotOwnTurn -> R.string.agent_settings_not_own_turn
        TextKey.SettingsGetAgentName -> R.string.agent_settings_get_agent_name
        TextKey.SettingsGetOwnerName -> R.string.agent_settings_get_owner_name
        TextKey.SettingsGetOwnerNameUnset -> R.string.agent_settings_get_owner_name_unset
        TextKey.SettingsGetTheme -> R.string.agent_settings_get_theme
        TextKey.SettingsGetFps -> R.string.agent_settings_get_fps
        TextKey.SettingsThemeSystem -> R.string.agent_settings_theme_system
        TextKey.SettingsThemeLight -> R.string.agent_settings_theme_light
        TextKey.SettingsThemeDark -> R.string.agent_settings_theme_dark
        TextKey.DemoTitle -> R.string.agent_demo_title
        TextKey.DemoApp -> R.string.agent_demo_app
        TextKey.DemoTo -> R.string.agent_demo_to
        TextKey.DemoBody -> R.string.agent_demo_body
        TextKey.DemoStepOpen -> R.string.agent_demo_step_open
        TextKey.DemoStepFill -> R.string.agent_demo_step_fill
        TextKey.DemoStepApprove -> R.string.agent_demo_step_approve
        TextKey.DemoStepSend -> R.string.agent_demo_step_send
        TextKey.DemoWorking -> R.string.agent_demo_working
        TextKey.DemoApproved -> R.string.agent_demo_approved
        TextKey.DemoDenied -> R.string.agent_demo_denied
        TextKey.WaitWirelessDebuggingOff -> R.string.agent_wait_wireless_debugging_off
        TextKey.WaitNoWindow -> R.string.agent_wait_no_window
        TextKey.WaitElementsMissing -> R.string.agent_wait_elements_missing
        TextKey.WaitScreenshotUnavailable -> R.string.agent_wait_screenshot_unavailable
        TextKey.WaitProtectedWindow -> R.string.agent_wait_protected_window
        TextKey.WaitModelSlow -> R.string.agent_wait_model_slow
        TextKey.WaitConfirmDraft -> R.string.agent_wait_confirm_draft
        TextKey.WaitUnlock -> R.string.agent_wait_unlock
        TextKey.WaitNoEffect -> R.string.agent_wait_no_effect
        TextKey.WaitResultUnknown -> R.string.agent_wait_result_unknown
        TextKey.WaitMainDisplayFallback -> R.string.agent_wait_main_display_fallback
        TextKey.WaitVisionUnavailable -> R.string.agent_wait_vision_unavailable
        TextKey.FileWriteAsk -> R.string.agent_file_write_ask
        TextKey.FileWriteMore -> R.string.agent_file_write_more
        TextKey.FileWriteCreate -> R.string.agent_file_write_create
        TextKey.FileWriteReplace -> R.string.agent_file_write_replace
        TextKey.FileWriteAppend -> R.string.agent_file_write_append
    }
}
