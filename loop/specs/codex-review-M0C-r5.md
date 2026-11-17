Verdict: **FAIL — M0-C cannot be closed for the frozen emulator/test-app gate at commit 63192bdfa819346497309ba8bba2d7b8ed9a6fcd.** Safety Go on real phones remains closed.

I assessed the frozen C1′/C2′/C3′ claim, not the earlier claim of transactional control over third-party UI. Working HEAD was 8f266d166c8093fc49e7cea3afa881ea545f3033; the scoped diff against 63192bd was empty for the reviewed source and reports. The only workspace change made for this task is this review file. I inspected source and existing evidence, recomputed C3 statistics, and executed the actual Python retry-loop AST with fake dependencies; I did not rerun Gradle, install APKs, or operate an emulator/phone. Runtime totals below are supplied evidence, not tests rerun by me.

Probabilities below express rough confidence in the stated conclusion or controlled reproducer, not production incident frequencies.

| Frozen claim | Verdict | Basis |
|---|---|---|
| C1′: stale state cannot acquire a new admission after invalidation publication | **FAIL** | Android admission compares the snapshot’s cached version with itself, rather than the service’s live invalidation counter |
| C2′: one service-wide pre-admitted primitive; Stop acceptance ≤500 ms without waiting | **PASS-WITH-LIMITS** | Nonwaiting Stop and a shared flight slot are implemented; the complete cross-engine, exceptional-result and old-callback family is not demonstrated |
| C3′: measured delivery/publication and admission/API/effect windows | **FAIL as complete frozen evidence; useful limited measurements exist** | The 180 samples are real data, but they do not establish the full required provenance/timing coverage; their after-publication admissions also expose C1′ failure rather than an allowed undelivered-change window |

The decisive findings, ordered by severity, are these.

1. **[P1, blocking] The Android content fence is connected to a cached snapshot version.** Fact: `M0cService.onAccessibilityEvent` increments `ContentVersionTracker` at `m0c/src/main/java/dev/pocketagent/m0c/M0cService.kt:142`; `currentContentVersion()` reads that live tracker at :173. However, `DeviceObservationBackend.latestContentVersion()` returns its own `contentVersion` at `m0c/src/main/java/dev/pocketagent/m0c/DeviceBackends.kt:110`, which is assigned only while constructing an observation at :121. `ApprovalEngine` passes that cached getter to the gate at `m0c-core/src/main/kotlin/dev/pocketagent/engine/ApprovalEngine.kt:67`. The checks at `DispatchGate.kt:250` and :305 consequently compare the final snapshot with a value copied from that snapshot.

   A received event after final capture can advance the service counter without changing either value the gate compares. Reclassification and effect verification use the old immutable snapshot, so they do not repair the connection. A sensitive send can retain the same button pkg/window/ref/role/label while recipient/body changes; the final semantic click then reads the target’s changed input.

   This is inside the frozen test-app threat model and is not the pre-admitted-operation exception: the existing after-final hook is before flight acquisition, `DispatchGate.kt:185-190`. The smallest decisive experiment is the existing approved-send scenario with `pauseFinal=true`: after `after-final-held`, SET_INPUT to a different nonce, wait for a matching service invalidation/publication receipt, release final, and require zero admissions/input. Use a body-only change so live button-identity checks cannot accidentally reject it for another reason.

   The supplied C3 data is consistent with this defect: all 180 rows have publication before admission, by **38.722417–240.006333 ms**, with no post-mutation snapshot. For example, `m0c/e2e/c3-results.json:9-15` records publication 353078446501, admission 353209951460 and API entry 353210228001. `c3_samples.py:82-101` deliberately holds the gate before admission while mutating and letting events arrive. These are not measurements of a mutation that remained undelivered until admission. The data is not commit-pinned, so I use it as corroboration, not as a fresh runtime reproduction of 63192bd. Confidence in the source defect: **>99%**; confidence that the controlled approved-send test exposes it: **about 95%**.

2. **[P1, blocking evidence gap] The frozen event-routing family is not subscribed in Android.** `m0c/src/main/res/xml/accessibility_service_config.xml:3` still requests only window-state, windows and window-content changes; :9 still has notificationTimeout 50. No runtime eventTypes/setServiceInfo override was found in the reviewed service code. The frozen K04 family also requires text, focus, selection/text-selection and scroll events, with conservative handling of relevant IME/foreground/lifecycle changes.

   `R5ProtocolApiTest.kt:12-32` proves that a standalone counter increments for supplied string names. It does not prove Android delivers those event families to the service. A05 rotates the display and checks any invalidation count, `m0c/e2e/r5_android.py:185-198`; it does not test the missing subscriptions independently. A focus-only or selection-only change must be exercised with its actual event type and publication receipt. Confidence: **>99%** for subscription/coverage mismatch. This is a K04/A05 failure; I am not redefining every undelivered platform event as a C1′ violation.

3. **[P1, blocking evidence integrity] The “empty stages” retry rule can erase a post-action failure and run the scenario again.** At `m0c/e2e/run_e2e.py:778-787`, every exception is replaced by sent=0 and stages=[], without reading what actually happened. The retry predicate at :788-799 then treats that fabricated emptiness as evidence that retry is safe. Its markers include “no recovery after process kill”, which is raised after an E9 action may already have happened at :514-521. The next attempt clears target evidence at :344 and starts over.

   I executed the exact retry-loop AST with fake adb/reset functions: attempt one incremented a simulated effect counter and raised the recovery-timeout marker; attempt two incremented it again and returned PASS with sent=1. The actual loop retained only the second passing result. Observed probe output was **2 simulated effects, 1 retained passing result, sent=1**. This proves the harness policy can mask the first attempt; it does not claim I sent a duplicate message on a device.

   Limiting retry to attempt 0 does not fix loss of the first failure. Preserve attempt-local evidence/results, and fail if admission or effects occurred or their absence is unknown; an exception cannot itself certify empty stages. Confidence in this policy result: **100% in the isolated executed probe**.

4. **[P1, acceptance-process gap] Required red-first safety evidence is absent.** The frozen contract requires new discriminators to fail on 47f1bdc at their safety assertions. `loop/specs/T5FIX4-RED.md:16-21` explicitly states that new core tests could not run because APIs were absent. Its Android failures at :40-46 and explanations at :51-57 are mostly missing pause hooks, missing slow-SET_TEXT scaffolding or a missing release APK. These are not the frozen fail-before safety assertions. The report is candid about that distinction; its conclusion at :61 nevertheless overstates what “red” established.

   Existing controls may remain green, as agreed. Missing APIs/hooks must be bridged with instrumentation that leaves baseline policy unchanged, or the red-first requirement must be explicitly waived by the contract owner. It has not been met by the supplied record.

5. **[P2, unproven control] The claimed three-identical-geometry guard is not enforced in the reviewed observation loop.** `DeviceBackends.kt:57-68` defines a signature and :79-81 initializes stability variables, but :93-95 returns immediately for the first coherent active capture. I found no signature comparison/sample-count gate before that return. Do not credit the reported stability guard as K10 protection for non-sensitive coordinate taps. This is relevant to test-app liveness and wrong-hit exposure; the one pre-admitted operation and undelivered-change limits remain part of C3′. Confidence: **>99% by source inspection**.

The requested node/primitive questions have a narrower answer than “ACTION_CLICK makes target effects atomic”.

- **Recycled views, window swaps and delegates:** `DeviceBackends.kt:506-536` re-resolves a node and compares pkg/window/ref/role/label/enabled/clickable/on-screen, then invokes exactly one ACTION_CLICK. That is better binding than a raw coordinate. It does not pin the receiver’s application-level data item: resource IDs/labels can be reused by RecyclerView rows, and an AccessibilityNodeInfo describes a remote node whose data or handler may change. There is another scheduling interval after the validation and even another process boundary inside performAction. A custom AccessibilityDelegate can implement a different effect, multiple application effects, or perform an effect and return false. One platform invocation does not prove one external message/payment.

  Under the frozen C1′/C2′ platform-primitive claim, delegate behavior and changes after admission are limits of C3′, not by themselves new failures requiring a transactional target app. The approved test app has a known send handler at `m0target/src/main/java/dev/pocketagent/m0target/MainActivity.java:102-113`. They cannot justify a real-phone or arbitrary-target Safety Go. Changes received before admission must still fence the attempt; finding 1 means that part currently fails.

- **No sensitive gesture fallback:** `SemanticClickPolicy.kt:32-36` selects semantic click for sensitive Tap and rejects sensitive TapAt. `DeviceBackends.kt:536-548` maps false to UNKNOWN without retry. I found no native retry in that branch.

- **E9 crash point:** E9 is still a valid *narrow* crash-after-confirmed-effect/before-engine-completion case. `DeviceBackends.kt:541-546` now waits for the target editor to clear and sleeps 300 ms before killing. The target app appends sent.jsonl before clearing its input, `MainActivity.java:109-112`. This deliberately makes the effect known to have completed before the kill. It does **not** exercise crash immediately after native entry, during the RPC, or before acknowledgement. Also `M0cService.kt:425-438` treats a missing editor as cleared, so the helper is not a general persistence proof; sent.jsonl is still needed. Separate crash boundaries in K12 remain necessary.

- **UNKNOWN → second dispatch:** No same-attempt native retry was found in the semantic-click branch or recover(), which never calls input. However, the harness retry in finding 3 can turn a first uncertain/recovery-failed attempt into another complete scenario. Additionally, submit() has no action-ID deduplication or explicit NEEDS_OWNER resume fence; current ScriptedPlan ends after the send result, so I do not claim that an autonomous product loop currently retries UNKNOWN. Repeating submit is not equivalent to replaying the same consumed approval token and must be assessed explicitly in the eventual caller.

C3′’s censored snapshot count needs a precise interpretation. **0/180 post-mutation snapshots is not, alone, an invalid measurement**: the injection is deliberately after the last snapshot, and `c3_samples.py:120-124` discards snapshots preceding the mutation. That metric is structurally unavailable at this injection point; retain the preceding snapshot/version separately rather than treating it as zero latency or an observed delivery bound.

The problem here is the inference made from it. The script still observes admissions/API calls after received invalidations without re-observation, and `T5FIX4-C3.md:39` explains that safe actions continue unless digest/identity checks fail. Frozen C1′ fences stale admissions for safe actions too. C3′ is not a waiver for a service event already received and published before admission.

Other measurement limits are material: the IME “mutation” uses a service mark before the adb key event, `c3_samples.py:95-98`, rather than a timestamp at actual IME-hide application; the first later invalidation is selected without matching its type/window to that mutation at :115-119; evidence readers in this measurement script suppress read/parse failures at :26-54; current sensitive semantic clicks do not emit the api-entry/ack timestamps used by this safe-gesture dataset; and `T5FIX4-C3.md:3` calls the emulator API 37 whereas the surrounding gate reports describe API 34. Actual build fingerprint, APK/source hashes and scenario-specific raw traces are needed to establish which environment/artifact each claim covers. The 180 samples remain useful empirical data, with no hard upper bound inferred.

The K/A family assessment is below; PARTIAL means the supplied tests/source do not establish the complete frozen parameterized family, even if the reported named tests pass.

| Family | Assessment | Evidence / missing discriminator |
|---|---|---|
| K01 | PARTIAL | R5ContractTest:50-96 tests generation publication during rebind, but the real Android live-content getter is cached |
| K02 | FAIL | After-final received-content path is not fenced; full invalidator × phase matrix is not demonstrated |
| K03 | PARTIAL | Android brackets capture with live version reads, DeviceBackends:84-102; core test :127-135 only checks API presence |
| K04 | FAIL | Counter API unit test is not service event subscription/routing; XML omits frozen families |
| K05 | PASS-WITH-LIMITS | Epoch assignment rechecks under admission, ApprovalEngine:87-96; supplied race uses timed waits rather than the fully controlled delayed-precondition schedule |
| K06 | PARTIAL | Actual SET_TEXT is now one call, M0cService:459-463; core R5 test :163-186 pauses rebind before native entry, not a started delayed SET_TEXT across all result variants |
| K07 | PARTIAL | Source shows one effectful call per current primitive path; the spy test :190-219 exercises fakes, omits Scroll, and does not validate actual platform entry traces |
| K08 | PARTIAL | Shared serviceFlight is wired by the service factory; ProtocolApiTest:37-43 tests a slot sequentially, not two engines/owners and late callbacks |
| K09 | PARTIAL | >= expiry boundary and single-consumption checks exist; full prior-session/owner/all-phase matrix is not demonstrated |
| K10 | PARTIAL | Semantic identity/primitive-policy unit tests exist; actual recycled receiver, ambiguous hit and focused-IME ownership variants are incomplete; geometry sampling claim is not implemented |
| K11 | PARTIAL | Stop does not wait for admission; reflection checking rebind’s parameter count is insufficient: semantic rebind still reaches service.recorder I/O at DeviceBackends:280 |
| K12 | PARTIAL | No recovery dispatch; late-auth-after-Stop and one fake UNKNOWN are tested, but old-owner callbacks, native-call crash boundaries and slot provenance are incomplete |
| A01 | FAIL | r5_android.py:252-264 composes E16/E17, whose mutation is before the final snapshot; this is not the required late received event after final capture |
| A02 | PARTIAL | Real text mutation in the app/IME bracket is tested, :83-106; not the full mixed owner/IME/version set |
| A03 | PARTIAL | Real delayed SET_TEXT/one attempt is useful; :140-144 uses a self-reported latency field, and all promised result/fallback variants are not covered |
| A04 | PARTIAL | :148-169 covers a safe pre-admitted tap plus Stop; owner/content/expiry variants and immutable permit traces are missing |
| A05 | FAIL | :172-198 tests rotation plus any invalidation count; missing event families and focus/lock/reconnect routes are not established |
| A06 | PARTIAL | :265-275 merely composes E13/E9; E13 now uses semantic click, so gesture-delay injection is not evidence of a delayed semantic-click acknowledgement |
| A07 | FAIL | Strict readers exist, but outer retry discards failure evidence; release manifest probe at :227-231 does not check aapt2 exit status |
| A08 | PARTIAL / insufficient for full C3′ | 180 empirical samples, 30 per family/load; snapshot N/A is disclosed, but correlation, IME timing, artifact identity and new primitive timing remain limited |

At least three additional attack routes beyond the named receiver/delegate/retry/crash questions are worth distinguishing; the first two are already gate blockers rather than merely future ideas.

| Route | Cheapest falsifying experiment | Confidence |
|---|---|---|
| Received invalidation bypass through cached-version wiring | Existing approved-send pauseFinal; change only body, await publication, release; require zero input | >99% source defect; ~95% controlled device reproduction |
| Focus/selection/scroll changes outside actual subscription | Emit each real event type independently while a stale snapshot is held; require its matching receipt and cancellation | >99% subscription mismatch; delivery details need runtime verification |
| Flight-slot denial of service on commit exception | Fake backend throws before native entry; inspect activePermit and submit a second action; Gate’s release finally at DispatchGate:343-361 is not entered if commit throws at :333 | ~95% source-derived; safe failure but service can remain wedged |
| Old gesture completion contaminates another action’s result | Timeout gesture A, start B, deliver A completion then B cancellation; M0cService:509-567 shares gestureCompleted globally while callbacks capture separate latches, so B can read A’s true flag | ~90% for the controlled callback ordering; not executed here |

The pre-mortem is a draft or conversation change after final capture but before admission: the owner approved A, the service receives B’s event, the gate consults its cached version, the still-identical Send node is clicked once, and the target sends B. The earliest signal is an invalidation version newer than the snapshot before admission, with no rejection or fresh snapshot; the current C3 dataset already has the corresponding publication-before-admission ordering. A secondary warning is a green suite after an exception/retry that did not retain the first attempt’s journal and effects.

The smallest next verification is therefore one approved late-body-change A01 case, with receipts and version values, plus the already-reproduced retry-loop evidence-loss assertion. These decide the current gate without another broad redesign. Closing it also requires effective Android event routing and satisfying or explicitly changing the frozen red-first/coverage acceptance conditions. I am not reopening the accepted 4 dp overlay margin or changing C1′/C2′/C3′.

Evidence fingerprints used in this review:

- Frozen contract SHA-256: 24abba3e97143723e1da9c1c1ab2d7cd9e61b878f4dde6cf5b48e6ddabffd605
- c3-results.json SHA-256: fd25b4190535f4354ef0540670c99c4ade5049cee39b2dfbeba91eef8d0b5bc4
- last-results.json SHA-256: 1e151cb7f4bff02333e092ab237aec377619943beec758d2e851c4354812672d
- r5-android-results.json SHA-256: be9d53b1e3c048e5740d90558f173705bdd24d16aa59ac193b6d5d5649b5d507

