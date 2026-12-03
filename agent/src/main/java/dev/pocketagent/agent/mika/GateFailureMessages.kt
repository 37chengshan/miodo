package dev.pocketagent.agent.mika

/**
 * Actionable, Mika-style recovery hints for every refusal/failure code emitted by the host gate
 * (`ApprovalEngine`, `DispatchGate`, `DeviceInputBackend`, `HitTest`, and [GateScreenPort]).
 *
 * Passed as [com.wangzan101.mika.core.uistate.ActionResult.Failed.hint] so `ScreenContext.action` appends clear
 * "what failed, what to try next" guidance while preserving the exact machine-readable error code for callers and
 * tests. Mirrors Mika's `FAILURE_MESSAGES` (`mika-loop-core/src/main/resources/prompts/feedback/tools.md:111-264`).
 */
internal object GateFailureMessages {

    private val MESSAGES: Map<String, String> = mapOf(
        // Snapshot / ref / targeting refusals from GateScreenPort
        "snapshot_stale" to "The screen has moved on since that snapshotId. Read the screen again (or use the latest screen field) and retry with the new ref and snapshotId.",
        "snapshot_unknown" to "That snapshotId is unknown or too old. Call phone_observe and use the snapshotId and refs it returns.",
        "ref_not_in_observation" to "That ref is not in the current snapshot. Read the current element list and pass a valid @eN ref from the latest snapshotId.",
        "target_not_found" to "The named Send control is not on this screen. Observe again and tap the app's own Send button (a real element from the latest snapshotId), or hand the composer back to the user.",
        "element_not_actionable" to "That element cannot be tapped directly and has no clickable container around it. Tap a nearby clickable row/button or scroll to bring the control into view.",
        "point_not_addressable" to "No actionable element sits under that point. Observe the screen and tap an element ref or a control's center.",
        "gesture_not_addressable" to "A gesture path needs at least 2 points (start and end). Use phone_swipe for a single drag, or phone_scroll, phone_tap, or phone_back instead.",
        "read_only_commerce_refused" to "This is a read-only task. Read the visible details or use search, and leave the cart and orders as they are.",
        "multi_touch_unsupported" to "Multi-touch gestures are not supported on this path. Use a single-finger phone_swipe, phone_gesture, or phone_scroll instead.",
        "no_target_ref" to "No target element ref was given. Observe and pass the ref and snapshotId of the input field.",
        "no_scrollable_target" to "No scrollable container was found on this screen. Observe to check whether the page is already fully visible or try another control.",
        "no_foreground_window" to "No readable foreground app window is on this display right now. Call phone_diagnose to check whether the app closed or jumped to the main screen.",
        "escaped_to_main" to "The target app opened on the owner's main screen instead of the virtual display. Do not keep retrying on the empty virtual display: call hand_to_user or report that the app jumped to the main screen.",
        "display_lost" to "The virtual display is no longer present (wireless debugging or helper process disconnected). Stop acting on this display and inform the user.",
        "app_process_gone" to "The target app no longer has a window on this display (it closed or the system killed its process). Relaunch the app with phone_launch_app or inform the user.",
        "capture_unavailable" to "The screen has no readable accessibility nodes and screen capture failed. Do not spin blindly: call hand_to_user so the user can handle this step.",
        "screenshot_secure" to "The current page is protected by FLAG_SECURE and hides its content from screenshots. Call hand_to_user so the user can complete this step.",
        "helper_noframe" to "The virtual display has not rendered any frame yet. Wait briefly or check whether the app finished launching.",
        "vd_frame_stale" to "The virtual display did not produce a current frame. Stop acting on its old picture and ask the owner to continue on the main screen.",
        "file_never_appeared" to "Static screenshot capture did not appear on the virtual display. Use phone_diagnose or hand_to_user if the page has no accessibility nodes.",
        "no_task_device" to "No virtual display capture device is attached to this display. Call phone_diagnose or hand_to_user.",
        "no_lease_for_display" to "The virtual display lease is no longer registered. Stop acting on this display and inform the user.",
        "no_target_window" to "No capturable target app window was found on this display. Call phone_diagnose to check if the app closed or moved.",
        "inline_timeout" to "Inline screen capture timed out on the virtual display helper. Retry once or call hand_to_user if the screen stays unreadable.",
        "app_not_installed" to "This app is not installed on this phone and cannot be opened. Do NOT call phone_list_apps or retry launching it, and do NOT reply with plain text as if the task succeeded — immediately call end_not_done with a clear reason in the user's language explaining that the app is not installed.",
        "launch_refused" to "That app could not be opened here (not installed, blocked, or not allowed for this task). Call phone_list_apps to pick an installed app, or tell the user which app is missing.",
        "launch_blocked_by_system" to "The system refused to open that app or the app crashed before reaching the foreground. Call phone_list_apps only if unsure of the package; do NOT keep retrying the same launch — if it still fails to open, immediately call end_not_done in the user's language.",
        "invalid_package" to "No package name was given. Call phone_list_apps and pass one of the listed package names.",
        "gate_error" to "The host approval gate threw an unexpected error and nothing was dispatched. Observe the screen before retrying.",
        "unknown_outcome" to "The device accepted the input but its outcome could not be confirmed. Do not repeat blindly: observe the screen first to check whether it took effect.",
        "refused" to "The host gate refused this action and nothing was dispatched. Observe the screen and try a different control or approach.",
        "read_only_toggle_refused" to "This task is read-only: tapping a switch, checkbox, or toggle row would flip the setting instead of reading it. Read its current checked/unchecked state from the element list and report it directly.",
        "read_only_slider_refused" to "This task is read-only: tapping or dragging a slider or stepper would change the current level instead of reading it. Read its current value or position from the screen and report it directly.",
        "read_only_mutation_refused" to "This task is read-only and cannot modify settings, edit fields, or create alarms/events. Read the visible state from the screen and answer directly.",
        "send_requires_single_action" to "Use a single tap on the Send button and wait for owner approval.",
        "alarm_label_requires_ui" to "Virtual-display system shortcuts drop text labels for safety. Do not retry the shortcut with a label: open the Clock app on this display with phone_launch_app and set the alarm and its label in the UI.",
        "timer_label_requires_ui" to "Virtual-display system shortcuts drop text labels for safety. Do not retry the shortcut with a label: open the Clock app on this display with phone_launch_app and set the timer and its label in the UI.",
        "alarm_date_requires_ui" to "The alarm shortcut cannot select the requested date. Hand this back to the owner to verify the date in Clock.",
        "alarm_time_in_past" to "The requested alarm date and time is already in the past. Check the current time and date before setting the alarm.",

        // ApprovalEngine / SensitivityRules / DispatchGate
        "sensitive_field" to "That field is a password or verification-code input; the agent never types secrets. Call hand_to_user so the user can enter it themselves.",
        "key_submit_needs_field" to "A bare submit key (Enter/Search) is refused without a bound text field. Tap the on-screen search/submit button or the editable field instead.",
        "editor_action_requires_editable_target" to "The submit action requires an editable text field. Observe and target the actual input box.",
        "target_unobservable" to "The target element could not be found on the current screen. Observe again and use a fresh ref.",
        "target_unobservable_at_commit" to "The target disappeared before the input committed. Observe the screen to see what changed before retrying.",
        "effect_unobservable" to "The screen did not expose enough context to verify this sensitive action. Observe again and check the recipient/content, or call hand_to_user.",
        "effect_digest_mismatch" to "The screen content changed while waiting for approval, so the action was cancelled. Observe and confirm the current draft before trying again.",
        "effect_changed_at_commit" to "The screen content changed at the moment of commit, so the action was cancelled. Observe first before retrying.",
        "effect_unverified" to "The action was dispatched but its effect could not be verified on screen. Do not repeat blindly: observe first to check whether it succeeded.",
        "auth_cancel" to "The user declined or cancelled the approval prompt, so nothing was done. Do not retry the same action without asking the user.",
        "auth_fail" to "Approval authentication failed, so nothing was done. Ask the user or call hand_to_user.",
        "approval_expired" to "Nobody answered the approval in time, so nothing was done — the owner did not refuse it. You may ask again: observe first, then retry the step (a fresh approval card is shown), or call hand_to_user if the owner is away.",
        "no_secure_lock" to "The device has no secure lock configured for approval authentication. Call hand_to_user so the user can perform this step.",
        "stopped" to "The run was stopped; do not issue further actions.",
        "blocked_app" to "This app is on the protected blocklist (banking, wallet, or password manager) and cannot be read or operated. Call hand_to_user or end_not_done.",
        "own_ui" to "That target belongs to the agent's own UI and cannot be operated. Observe the target app instead.",
        "not_approved" to "This action requires owner approval that was not granted. Do not repeat it without user confirmation.",
        "stale_epoch" to "The run context changed while this action was pending. Observe again before continuing.",
        "foreground_mismatch" to "Another app came to the foreground before this action ran, so it was cancelled. Observe to see what is in front now.",
        "foreground_changed_at_commit" to "The foreground app changed at commit time, so nothing was sent. Observe to see which app is in front.",
        "target_identity_changed" to "The control under that ref changed before the tap committed. Observe again and tap the updated ref.",
        "display_binding_changed" to "The task's display session changed or disconnected. Observe again or report that the display was lost.",
        "approval_snapshot_stamp_mismatch" to "The screen snapshot changed between approval and commit. Observe again before retrying.",

        // DeviceInputBackend / M0cService / HitTest
        "text_not_landed" to "The text did not appear in the field when read back. Observe to check the field's current text, tap the input box to focus it, and try again.",
        "scroll_failed" to "The container refused to scroll further in that direction (likely already at the end). Observe to check whether you reached the bottom/top or try another scrollable container.",
        "nothing_to_scroll" to "No scrollable view was found in this window. Observe to check whether all content is already visible.",
        "node_missing" to "The target UI node is no longer present on screen. Observe again and use a fresh ref.",
        "bounds_unavailable" to "The target has no usable on-screen bounds (it may be off-screen or collapsed). Scroll it into view, observe, and retry.",
        "point_offscreen" to "The tap coordinates lie outside the visible display. Observe and use coordinates within the 0-999 viewport.",
        "long_press_target_offscreen" to "The long-press target is off-screen. Scroll it into view and observe first.",
        "editor_target_not_editable" to "That element is not an editable input field. Observe and pass the ref of the actual text box.",
        "ime_action_unavailable" to "No on-screen keyboard action button was visible. Tap the app's own search/send button on screen instead.",
        "key_not_allowed" to "That key code is not permitted on this device path. Use an on-screen control or a supported navigation key instead.",
        "key_unavailable" to "Key injection is unavailable on this display. Use an on-screen control (or phone_back for Back) instead.",
        "back_unavailable" to "System back could not be delivered on this display. Tap the page's own back or close button instead.",
        "swipe_unavailable" to "Swipe gesture could not be enqueued on this display. Try phone_scroll or tap navigation controls instead.",
        "gesture_not_enqueued" to "The touch gesture could not be dispatched by the accessibility service. Wait briefly, observe, and retry once.",
        "gesture_ack_missing" to "The touch gesture was sent but its completion callback timed out. Observe the screen before deciding whether to retry.",
        "occluded_by_window" to "Another window is covering that target (such as a dialog, keyboard, or overlay). Dismiss or close the covering window first, then observe and retry.",
        "occluded_by_own_ui" to "An agent overlay was covering that point. Observe and retry.",
        "occluded_by_system" to "A system dialog or overlay is covering that target. Handle or dismiss the system prompt first, then observe.",
        "occluded_by_overlay" to "An overlay window is covering that target. Dismiss it first, then observe and retry.",
        "off_screen" to "The target point is outside the display bounds. Scroll it into view and observe again.",
        "cancelled_before_commit" to "The action was cancelled before reaching the device. Observe if the task is still active.",
        "cancelled_at_commit" to "The action was cancelled at the commit boundary. Observe if the task is still active.",
        "prepare_exception" to "Preparing the input failed unexpectedly. Observe the screen before retrying.",
    )

    /** All static hint texts, exposed for tests verifying every referenced tool name is offered. */
    internal fun allStaticHints(): Map<String, String> = MESSAGES

    /** Returns an actionable hint for [code], or a safe fallback for prefixed/unknown host codes. */
    fun hintFor(code: String?): String? {
        if (code.isNullOrBlank()) return null
        MESSAGES[code]?.let { return it }
        return when {
            code.startsWith("observation_") ->
                "The screen observation was stale or did not match this display ($code). Call phone_observe and retry with the fresh snapshot."
            code.startsWith("occluded") ->
                "Another window is covering the target ($code). Dismiss the covering dialog or overlay, then observe and retry."
            code.startsWith("semantic_target_") || code.endsWith("_at_rebind") || code == "prepared_geometry_changed" ->
                "The target changed or moved before the input committed ($code). Observe the screen and retry with the new ref."
            code == "accessibility_click_rejected" ->
                "The target rejected an accessibility click. Observe the screen and try tapping a parent row or another control."
            code.startsWith("helper_error:") ->
                "The virtual display helper failed to capture the screen ($code). Call phone_diagnose or hand_to_user instead of retrying blindly."
            else -> null
        }
    }
}
