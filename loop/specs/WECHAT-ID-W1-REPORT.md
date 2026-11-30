# W1 · WeChat identity type and reader

Branch `37chengshan/wechat-id`, based on `backend-close` / `9beaf015`.

## What changed

- `agent/src/main/java/dev/pocketagent/agent/crossapp/WeChatIdentityProof.kt`
  - Strong/weak/ambiguous/refuse strength.
  - Account scope, contact/group kind, independent conversation key, producer source enum, and a frame/window/
    navigation binding (display, lease, window, package, frame, navigation).
  - The strong route is `wechat-id:v1:<redacted-account>:<kind>:<redacted-key>`.
  - Logging uses a stable short digest and never prints a raw account, key, or title.
- `agent/.../crossapp/WeChatConversation.kt`
  - `readWeakTitle` is the visible-title path and keeps the legacy `wechat-title:<title>` route. It is weak and
    has no upgrade path.
  - `read` accepts an optional `WeChatIdentityProof` and a current `WeChatIdentityFrame`. A proof can produce a
    versioned route only when the account, kind, key, trusted source and binding all match. Missing facts stay on
    the weak title path; a collision is `Ambiguous`; a binding mismatch is `Unreadable`.
- `agent/src/test/resources/wechat-id/synthetic/*.synthetic.tsv`
  - Synthetic-only fixtures. They deliberately contain no real WeChat internal ID format; W0 will supply the
    real fields.

## W1 review fixes

- `SYNTHETIC_FIXTURE` is removed from the production source enum. `HOST_NAVIGATION` and `HOST_TREE` are the only
  sources that can make a proof strong; the synthetic fixtures continue to be named `*.synthetic.tsv` but carry
  `source=HOST_NAVIGATION`, representing a future host producer. `OCR`, `MODEL_TEXT`, `TITLE_ONLY` are tested as weak.
- `WeChatIdentityFrame.of()` no longer guesses a WeChat window. With no foreground window it returns
  `windowId=-1`, `pkg=""`; `assess()` refuses either an unknown binding or unknown current frame. Two unknown
  windows therefore can match each other structurally but can never become strong.
- `candidates` is already a `Set`; the redundant `.distinct()` was removed.
- `leaseId`, `frameId`, `navigationId` null policy remains deliberately deferred to W0/W2, per the review.

## Tests

| suite | tests | failures |
|---|---:|---:|
| `WeChatIdentityProofTest` | 12 | 0 |
| `WeChatConversationTest` | 8 | 0 |
| full `:agent:testDebugUnitTest` | **2522** | **0** |

Covered:
- same title + different strong keys → different routes;
- contact vs group → different routes;
- missing account or independent key → weak (or unreadable with no title);
- candidate collision → ambiguous and no route;
- cross-frame, cross-window, cross-display, cross-lease, cross-package → refuse;
- two frames with no foreground window (`windowId=-1`, `pkg=""`) → refuse, never strong;
- `HOST_NAVIGATION`/`HOST_TREE` are the only strong sources; `OCR`, `MODEL_TEXT`, `TITLE_ONLY` → weak;
- template/profile text, model text, member count, and a chat bubble containing `微信号…` → weak, never strong;
- old `wechat-title:` route is never versioned/strong;
- logs/route do not contain the raw synthetic account or key.

## Waiting for W0 / W3

W0 must fill the real producer facts: where the account scope comes from, how contact vs group is observed,
which independent key is actually stable across re-enter/restart, and the real frame/window/navigation identifiers.
No production source is invented here; a proof is strong only when W2 supplies trusted facts and an exact binding.

W3 must pass the proof plus the current frame into `WeChatConversation.read`; this task does not touch
`EngineSession.kt`. Until that wiring exists, `read(observation)` remains the legacy weak title path.

## Commands

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest -Pmiodo.unseeded --offline
```

Full output grep for `FAILED` is empty.
