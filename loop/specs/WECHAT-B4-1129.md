# B4 durable send recovery (offline)

## Adapter

`agent/src/main/java/dev/pocketagent/agent/crossapp/PendingSendRecovery.kt` is the only new seam. It wraps the
existing `SendLedger` and deliberately exposes **no send method**:

- `pending()` — `Dispatching` / settled `Unknown` records that may have reached the screen, read from the durable
  prefs store.
- `blocks(draft)` — the same content identity (`pkg + conversation route + folded-body hash`), across a new run id
  and a new approval id, so a restart cannot treat its retry as a first attempt.
- `linkDropped(draft)` — writes the one outcome a lost reply may become, `Unknown`; it never writes `NotSent`.
- `settleFromScreen(key, before, after, approved)` — read-only `SendLedger.reconcile`; an outgoing bubble plus an
  empty box proves Delivered, the same words still in the box proves NotSent; anything else leaves Unknown.

## Exact host wiring (shared file owner applies)

In `EngineSession`:

```kotlin
private val sendLedger by lazy {
    SendLedger(PrefsKeyValueStore(... SEND_LEDGER_PREFS ...))
}
private val sendRecovery by lazy { PendingSendRecovery(sendLedger) }
```

- At session start / task-card creation: `sendRecovery.pending()` supplies the “may have gone, unconfirmed” card;
  do not offer a retry button for those keys.
- When a run's screen returns after a link drop: call
  `sendRecovery.settleFromScreen(approved.ledgerKey, before, after, approved, sendBubbles)` and publish the result.
  Do not call `send()` from this path.
- The existing `SendLedger.beginDispatch` is still the gate callback; `PendingSendRecovery.blocks` and the guard's
  `conflicts` both read the same durable record.
- If `finishSend` cannot reach `record()` after a tap, leave `Dispatching`; it already blocks the next attempt. A
  process restart over the same `SharedPreferences` sees it.

## Tests (green)

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --tests 'dev.pocketagent.agent.crossapp.PendingSendRecoveryTest' -Pmiodo.unseeded --offline
```

`PendingSendRecoveryTest` covers: reservation survives a new `SendLedger` object and blocks a new run; a link-drop
Unknown is not retryable and cannot `beginDispatch` again; a fresh screen settles Unknown → NotSent only when the
box still holds the words with no new outgoing bubble; the owner origin survives the process boundary.

Untested on the device: actual process kill at the reservation/commit/receipt points and the prefs file's behavior
under Android's commit; these need the vivo crash matrix in BACKEND-PLAN §6.

B5 has not started; no B5 claims above.
