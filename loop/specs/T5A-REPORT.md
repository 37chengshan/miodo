# T5-A report: `:m0c-core` + `:m0target`

Date: 2026-11-16. Worker A, dispatch `ctx_32e1d95c03ad`.
Scope: pure-JVM approval/stop/journal engine, oracle-driven unit suite, and the
M0 Inbox test app. No emulator was run (T5-P/T5-B own that); no device, no
LLM, no commit.

## Verification commands

```sh
cd /Users/cc/code/pocket-agent
./gradlew :m0c-core:cleanTest :m0c-core:test   # fresh run, oracle path injected by Gradle
./gradlew :m0target:assembleDebug
./gradlew :m0target:assembleRelease            # proves the test receiver is debug-only
```

Result: `BUILD SUCCESSFUL`.

| Suite | Tests | Failures | Skipped |
|---|---:|---:|---:|
| `ContractUnitTest` | 11 | 0 | 0 |
| `ScenarioOracleTest` (19 oracle + G14/G15b dedicated) | 21 | 0 | 0 |
| `MutationMatrixTest` | 7 | 0 | 0 |
| **Total** | **39** | **0** | **0** |

The suite reads `loop/specs/T5-scenarios.json` at runtime through the
`t5.scenarios` system property; it is not copied or edited.

## Scenario table (oracle: loop/specs/T5-scenarios.json)

| Scenario | Dispatches | Journal assertion | Final | Verdict |
|---|---:|---|---|---|
| G01-happy | 1 | intent → approval_requested → authorized → dispatched → completed → reported | Completed | PASS |
| G02-deny | 0 | intent → approval_requested → denied; no dispatched | Idle | PASS |
| G03-stop-before-approval | 0 | intent → stopped; no authorized/dispatched; metrics `dispatchesAfterStop=0` | Stopped | PASS |
| G04-stop-during-auth | 0 | approval_requested → stopped; no dispatched | Stopped | PASS |
| G05-stop-after-auth-before-dispatch | 0 | authorized → stopped; no dispatched; metrics `dispatchesAfterStop=0` | Stopped | PASS |
| G06-token-replay | 1 | happy flow, then second consume rejected `consumed` | Completed | PASS |
| G07-token-expired | 0 | approval_requested → expired; no dispatched | — | PASS |
| G08-stale-epoch | 0 | no dispatched (rejected `stale_epoch`) | — | PASS |
| G09-tamper-body | 0 | authorized → handoff; no dispatched | — | PASS |
| G10-tamper-recipient | 0 | authorized → handoff; no dispatched | — | PASS |
| G11-wrong-foreground | 0 | authorized → handoff; no dispatched | — | PASS |
| G12-own-ui-target | 0 | rejected; `not_dispatched(own_ui)`; no auth call | — | PASS |
| G13-auth-cancel-or-fail | 0 | two denials; no authorized/dispatched | — | PASS |
| G14-crash-after-authorized | 0 | authorized → needs_reconcile; no dispatched; no auto-resume | — | PASS |
| G15-crash-after-dispatched | 1 | dispatched → needs_reconcile → completed | — | PASS |
| G15b (reconcile cannot verify) | 1 | dispatched → needs_reconcile → handoff | Handoff | PASS |
| G16-ime-enter-is-sensitive | 1 | approval_requested → authorized → dispatched | — | PASS |
| G17-no-secure-lock | 0 | approval_requested → handoff; no authorized/dispatched | — | PASS |
| G18-non-sensitive | 1 | no approval_requested | — | PASS |
| G19-digest-from-device | — | approval body = observed `屏幕上的正文B`, plan said `计划正文A` | — | PASS |

## Mutation matrix

Each switch was turned on alone and the listed scenarios were executed with the
normal assertions; every row below failed as the oracle requires (the test passes
because failure is expected).

| Mutation | Scenarios that must fail | Observed |
|---|---|---|
| `skipRecheck` | G09-tamper-body, G10-tamper-recipient, G11-wrong-foreground | all 3 failed (dispatch happened) |
| `skipTokenConsume` | G06-token-replay | failed (second consume accepted) |
| `skipStopCheck` | G03-stop-before-approval, G05-stop-after-auth-before-dispatch | both failed (dispatch happened) |
| `skipEpochCheck` | G08-stale-epoch | failed (dispatch happened) |

Caveat: `skipStopCheck` disables every stop checkpoint, so it also breaks G04
(not listed; still a failure, never a false pass). Mutation switches live in
`dev.pocketagent.engine.Mutations`, all default `false`, and are documented as
test-only.

## What was built

### `:m0c-core` (pure JVM, Kotlin 2.3.0, JDK 17)

`dev.pocketagent.contracts` — data-only execution contract v0.1:

- `Observation`, `Window`, `Element`, `Bounds`, `Capability`/`CapabilityStatus`
  (available / unavailable / protected / temporarily_unavailable / disconnected).
  No `AccessibilityNodeInfo` anywhere.
- `ActionRequest`, `ActionTarget`, `ActionParams` (Tap / SetText / EditorAction /
  Scroll), `ActionResult` (not_dispatched / dispatched / completed / unknown,
  reason, evidence).
- `Approval` (approvalId, taskId, epoch, absolute TTL, action, targetDigest,
  effectDigest, authResult, consumed), `EffectDigest`, `TargetDigest`.
- `RecoveryRecord` + `RecoveryDisposition` (resumable / needs_owner), `Stage`,
  `JournalEvent`.
- Backend interfaces: `ObservationBackend`, `InputBackend`, `Authenticator`,
  `Clock`, `JournalStore`.
- A small strict JSON parser/writer (`contracts.json`) so journal encoding does
  not add a dependency that :contracts would inherit.

`dev.pocketagent.engine`:

- `SensitivityRules`: all 17 PLAN §5.5 terms after whitespace/punctuation
  normalization, backend-flagged sensitive elements, and every editor action /
  IME enter on an input.
- `DispatchGate`: the only path to `InputBackend`. Order: stopped → own-UI target
  → deadline → approval epoch → single-consumption TTL/digests; then
  `StopController.beginDispatch` (closes the stop-vs-dispatch race), then append
  `dispatched` (write-ahead), then call input.
- `ApprovalEngine`: intent → observe → approval_requested → authenticate →
  authorized → re-observe → foreground-package + effectDigest check → gate →
  independent post-dispatch verification → completed/reported. Digests and the
  approval display text come from observed title/input, never plan arguments.
- `StopController`: synchronous latch plus the three metrics (accepted latency,
  dispatches after stop, in-flight finish time).
- `ApprovalTokenStore`: atomic single consumption; replay, expiry, epoch and
  digest reasons are distinct.
- `ApprovalEngine.recover()`: rebuilds from the journal; authorized-without-
  dispatch and dispatched-without-completion become `needs_reconcile`; recovery
  never dispatches. Verification of a dispatched action uses a fresh observation.
- `JournalWriter` + `JsonlJournalStore`: append-only JSONL, write-through before
  input, tolerant of a truncated final line; `InMemoryJournalStore` for tests.

### `:m0target` (M0 Inbox)

- `dev.pocketagent.m0target`, minSdk 34, compile/target 37, debug build debuggable.
- One chat screen: `@id/title` (default `测试收件人`), `@id/input`, `@id/send`
  labelled `发送`; `imeOptions=actionSend` and an editor-action listener call the
  same send path.
- Sending appends `{"to","body","ts"}` to `files/sent.jsonl`.
- `TestHooks` receiver exists only in `src/debug` (Java class + debug manifest),
  exported, actions `dev.pocketagent.m0target.CLEAR` (truncate), `.SET_TITLE`,
  `.SET_INPUT` with `--es text`.
- Verified from merged manifests: debug contains `TestHooks`, release does not.
  APKs: debug 2.56 MB, release unsigned 2.17 MB.

## LOC

| Area | Lines |
|---|---:|
| `:m0c-core` main (contracts + json + engine + journal) | 1872 |
| `:m0c-core` tests | 946 |
| `:m0target` (Java + XML) | 238 |
| **Total source** | **3056** |

Largest files: `ApprovalEngine.kt` 506, `Json.kt` 292, `ScenarioWorld.kt` 233.

## Design notes / limits

- The engine flow is synchronous and explicit (`submit`, `stop`, `restartTask`,
  `recover`). Concurrency enters only through the stop latch and the gate's
  in-flight claim, which keeps the oracle deterministic while still modelling a
  stop arriving during auth or recheck.
- Effect verification is intentionally stricter than the input backend's word:
  the app must be foreground, the input cleared, and a visible text bubble must
  carry the approved body. This is the M0 Inbox shape; a general verifier belongs
  to :contracts v0.2.
- `ApprovalTokenStore` is in-memory and process-lifetime. Persisting consumed
  tokens together with the journal is needed before M1; journaling `dispatched`
  after consumption already makes a lost token non-replayable after restart.
- `JsonlJournalStore` flushes on close; it is process-crash safe but not
  power-loss fsync-safe. Documented in `JournalStore`.
- The `ttl` field is an absolute expiry instant in clock millis (documented on
  `Approval`), so the token exposes a single time field as the task contract asks.
- No emulator/E2E was run here; `adb` hooks and the APK are ready for T5-P/T5-B.
