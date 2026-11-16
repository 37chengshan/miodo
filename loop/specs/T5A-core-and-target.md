# Task T5-A: :m0c-core (pure JVM approval/stop/journal engine) + :m0target test app

IMPORTANT: work only in /Users/cc/code/pocket-agent (cd there). Read-only for you: loop/specs/T5-scenarios.json (the oracle), PLAN excerpt below, m0/llm/**. Never touch esp32-phone-agent/exam/, m0/out/, the physical phone. Do not commit. If a scenario looks wrong, use orchestration `ask` and end your turn — do not change or special-case it.

## Context
pocket-agent is an Android phone agent (accessibility service). M0-C proves the approval path: plan wants to tap "发送" in a test app → approval requested → owner authenticates → engine returns to target, RE-OBSERVES, checks the effect digest → dispatches exactly once → independent verification. Stop must win at every moment. No LLM in M0-C (scripted plan).

Execution contract (PLAN §3.3) — model these as Kotlin types in package dev.pocketagent.contracts (they become :contracts v0.1, so make them clean, documented, data-only):
- Observation: taskId, epoch, windows (pkg, type, ownedByUs), capturedAt, generation, elements; capability results available/unavailable/protected/temporarily_unavailable/disconnected.
- Element: ref, role, label, value, sensitive, pkg, windowId, bounds, visible, actionable. Never AccessibilityNodeInfo.
- ActionRequest: actionId, toolCallId, observationGeneration, target, params, expectedEffect, deadline.
- ActionResult: not_dispatched | dispatched | completed | unknown, reason, evidence.
- Approval: approvalId, taskId, epoch, ttl, action, targetDigest, effectDigest, authResult, consumed.
- RecoveryRecord: stage, executed results, unreported results, resumable | needs_owner.

## Deliverables
1) Gradle module :m0c-core (pure JVM Kotlin 2.3.0/JDK17, add include to root settings.gradle.kts; it must build with `./gradlew :m0c-core:test`). Contains:
   - the contract types above;
   - interfaces ObservationBackend, InputBackend, Authenticator (requestAuth(approval) -> success/cancel/fail/no_secure_lock), Clock, JournalStore;
   - SensitivityRules (PLAN §5.5 word list incl. 发送/提交订单/去结算/立即购买/充值/提现/红包/打赏/开通/续费/卸载/注销/恢复出厂/清除数据/发表/评论/转发; IME enter / editor action on an input counts as sensitive submit);
   - ONE dispatch gate: every ActionRequest passes through it; it checks stopped, epoch, own-UI target, token validity (single consumption, TTL, epoch, digest), and writes the Journal BEFORE calling InputBackend (write-ahead);
   - approval flow: request → authenticate → re-observe → verify foreground pkg + effectDigest computed from OBSERVED recipient(title)/body(input) → dispatch → verify → report;
   - StopController: stop() is accepted synchronously; record 3 metrics (stop accepted latency, dispatches after stop, in-flight finish time);
   - Journal: append-only JSONL file store + recovery that rebuilds state and yields needs_reconcile for anything past authorized without completed;
   - test-only mutation switches listed in the oracle (default off).
2) Tests: a JUnit5 suite that loads loop/specs/T5-scenarios.json and runs every scenario with fakes (FakeClock, fakes for backends), asserting dispatches/journal/forbidden/final exactly as specified; plus the mutation matrix (each switch ON → listed scenarios fail; implement as tests that expect failure). Report it.
3) Android app module :m0target ("M0 Inbox", applicationId dev.pocketagent.m0target, minSdk 34, compile/target 37, debuggable debug build, no Compose needed): one chat screen with TextView id/title (recipient, default "测试收件人"), EditText id/input, Button id/send text "发送"; send also on IME action (imeOptions=actionSend). Sending appends {"to","body","ts"} to files/sent.jsonl. Test hooks: a receiver declared ONLY in src/debug/AndroidManifest.xml, exported=true (acceptable: debug build of a test app only), class .TestHooks, triggered by `adb shell am broadcast -n dev.pocketagent.m0target/.TestHooks -a <ACTION> [--es text <t>]` with actions dev.pocketagent.m0target.CLEAR (truncate sent.jsonl), .SET_TITLE, .SET_INPUT. Release build has no such receiver. Build: `./gradlew :m0target:assembleDebug`. Do NOT run an emulator in this task (another worker owns it); just build.
4) loop/specs/T5A-REPORT.md: test command + counts, scenario table PASS/FAIL, mutation matrix, LOC, design notes.
worker_done with the report summary.