Coordinator: second review request — milestone M0-C (approval vertical slice). Same read-only rules. HEAD is now on branch loop/m0d (latest commits d1c15a6 + a chore commit).
## What
Adversarial review of the approval/stop/journal engine and its Android wiring: can ANY path dispatch the sensitive action without a valid, fresh, single-use, owner-authenticated approval whose effect digest was re-verified on the device? And does stop always win?
## Why
This gate is the product's real safety boundary (model output and screen text are untrusted; prompt injection is assumed). A bypass means the phone sends messages/pays without the owner.
## Known trade-offs (do not re-argue)
- M0-C uses a scripted plan, no LLM. Placeholder UI (real UI comes later). Emulator only so far (vivo device checks are queued).
- PIN automation in tests; BiometricPrompt BIOMETRIC_STRONG|DEVICE_CREDENTIAL.
- Known gap C1 (m0/findings.md): system credential UI covers our capsule, so the owner cannot press our Stop during auth; we plan a notification action / cancel-equals-stop.
## Allowlist (read ONLY these)
m0c-core/** ; m0c/** (except m0c/e2e/emulator.log) ; m0target/** ; loop/specs/T5-scenarios.json ; loop/specs/T5B-e2e.json ; loop/specs/T5A-REPORT.md ; loop/specs/T5B-REPORT.md ; m0/proto-auth/NOTES.md ; m0/findings.md sections "M0-C" and "F1".."F6" ; the PLAN excerpt inside loop/specs/T5A-core-and-target.md. NOT m0/out/, m0/llm/results/, local.properties.
## Focus
1. Gate bypasses: TOCTOU between re-observe and dispatch; epoch/task confusion; token reuse across restarts; journal write-ahead ordering vs crash; reconcile marking completed when it cannot know; own-UI detection by package only (spoofable by an overlay from another app? by WebView?); IME/editor-action and long-press/gesture paths that skip SensitivityRules; coordinate taps that land on a sensitive button without a sensitive label (PLAN 5.5 #3 blind spot).
2. Android wiring: exported components / debug-only receivers leaking into release; who can send commands to the service; ApprovalActivity launch/intent spoofing (can another app start it with a forged approval?); BiometricPrompt result handling (CryptoObject not used — does that matter here?); what happens on screen lock, rotation, process death during auth.
3. Oracle gaps: scenarios that would still pass while the product is unsafe; propose concrete new scenarios.
Freedom, pre-mortem, red-team, ">=3 unlisted risks with cheapest falsifying experiment", facts/inferences/uncertainty + rough probabilities — same as last time. <= 1200 words, severity-ordered, file:line.