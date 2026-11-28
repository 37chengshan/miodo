# SMC-C · chat messages, the data layer (C2, C1, C5)

Branch `37chengshan/smc-c`, started from `a2d035a7` and merged `37chengshan/mika-port` at `2365d20f` (F5C-B3)
before touching `MikaChatModel` or `OkHttpChatClient`, as instructed. No UI/Compose file is in this diff: what
ships here is parsed data, one row that grows, and one re-send.

Command run last, after every edit:

```
ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew :mika-loop-core:test :agent:testDebugUnitTest \
  :appui:testDebugUnitTest -Pmiodo.unseeded --offline
```

Result: **BUILD SUCCESSFUL** — 1576 + 1966 + 655 = 4197 tests, 0 failures, 0 errors.

## 1. What changed

| item | where | what |
| --- | --- | --- |
| C2 blocks | `appui/…/appui/markdown/MdBlock.kt` | block model: para, heading, code (+language), quote, bullet/ordered list, GFM table (header, per-column alignment, width hint), rule; inline runs carry bold/italic/code/strikethrough/link |
| C2 parser | `appui/…/appui/markdown/MarkdownModel.kt` | commonmark-java + GFM tables + strikethrough → the block model; `toPlainText` for copy/quotes; a reply that cannot be parsed is one plain paragraph |
| C2 streaming | `appui/…/appui/markdown/StreamingMarkdownPreview.kt` | Mika's preview ported: unclosed emphasis/strikethrough/inline code closed, an unfinished link shows its label, a table whose divider has not arrived is flattened to `a · b`, an open fence is left verbatim |
| C1 old engine | `agent/…/PartialPlanReply.kt`, `PlanContext.reply`, `LlmPlanner.kt`, `EngineSession.publishReplySnapshot` | the visible field of a half-written plan document becomes the answer row's text; the row is created on the first word and re-published in place (same id) by every later snapshot |
| C1 Mika engine | `agent/…/mika/MikaChatModel.kt`, `EngineSession.mikaRunFactory` | the model's `onText` callback now hands over the **whole visible text so far** (the `StreamingChatModel` contract), accumulated per attempt; the session subscribes with `onVisibleText` and writes the same row |
| C1 finishing | `EngineSession.publishAssistant` → `finalizeStreamedReply` | if this send's answer was streamed, its row is rewritten to the parsed answer instead of appending a second copy |
| C5 contract | `agent/…/RetryFrom.kt`, `RetryFromRules.kt`, `AgentSession.retryFrom`, `Texts.kt` + both `strings.xml` | ask an earlier owner sentence again: pure decision (busy → refused, not-owner-row → refused, blank → refused), then the ordinary send path with that row's attachments; nothing is removed from the history |
| C5 implementations | `EngineSession.retryFrom`, `FakeAgentSession.retryFrom` | one call either sends and returns `Asked`, or sends nothing and returns `Refused(reason)` |
| dependency | `appui/build.gradle.kts`, `NOTICE` | `org.commonmark:commonmark{,-ext-gfm-tables,-ext-gfm-strikethrough}:0.30.1` (BSD-2-Clause), resolved online once, recorded in NOTICE |

## 2. Tests (all green at the commit below)

| suite | tests | what it proves |
| --- | ---: | --- |
| `MarkdownModelTest` | 22 | every block kind has a literal snapshot: inline runs and their flattening, 6 heading levels, fenced/indented code with language, quote nesting past the depth budget, bullet vs ordered start, table header/rows/alignment/widths/cell padding, rule, one full mixed reply, `toPlainText` |
| `StreamingMarkdownTest` | 18 | each preview rule; **every prefix** of a realistic mixed reply parses without throwing and without losing the last character the model wrote |
| `PartialPlanReplyTest` | 10 | nothing visible before the value starts; text grows as it arrives; task JSON never becomes text; whole escapes only; surrogate pairs never split; fence/whitespace/BOM; last field wins |
| `LlmPlannerReplyStreamTest` | 5 | the real planner hands snapshots to `PlanContext.reply`, a task publishes none, the last snapshot is the parsed answer and appears once, clarify streams, non-JSON prose stays whole |
| `MikaChatModelStreamingTest` | 9 | snapshot not delta; reasoning excluded; tool fragments and `""` are not output; a retry's first snapshot is its own; streamed == non-streamed answer; a cut stream keeps what was shown (trace `reply` too); a cancel publishes no finished reply |
| `MikaPathWiringTest` | 7 | (existing suite extended) the Mika factory subscribes `onVisibleText` to the session's own send token |
| `EngineReplyStreamTest` | 5 | through the real session: one row grows and ends as the parsed answer (never two), Stop keeps the words received, a task plan publishes no answer, a clarify row is finalised once, a failed plan leaves nothing live |
| `RetryFromRulesTest` | 8 | the pure decision: owner row → ask; reply/thought/unknown id → refused; running task and frozen wait → refused with `Running`; blank → `Blank` even while busy |
| `EngineRetryFromTest` | 6 | through the real session: the same words sent twice and the first row kept; both attempts keep the picture; a running task refuses with `Running` and sends nothing; a reply is refused; an unknown id changes nothing; a double tap sends once |
| `FakeAgentSessionTest` | 3 | (extended) the gallery behaves like the session for C5 |

Unchanged suites that guard these files were run too: `AssistantIsModelTextTest`, `NoticePanelTest`,
`EngineHonestyTest`, `NoHardCodedCopyTest`, `TextPlaceholderTest`, `EngineReplyTest`, `EngineThoughtTest`.

### A source-scan test that caught a comment

`EngineLiveFrameTest.runEndAndStopClearFrame` asserts that `liveFrames.end(runId)` appears within the first 1200
characters of `stop()` — a window, not a behaviour. A C1 comment added to `stop()` pushed that line to offset 1375 and
the test went red for a comment about **code that was deleted anyway** (the explicit handle clear was dead: `sendToken++`
already refuses late snapshots). The comment went; the test is meaningful and was not touched. Recorded here because
it is the one failure the first full run reported (655 tests, 1 failed), and it was mine.

## 3. Mutations (change removed → must go red)

Commands were the narrow suite of the changed code, run per mutation, file restored after each.

| mutation | suite | result |
| --- | --- | --- |
| bullet list numbered `?: 1` | MarkdownModelTest | 2 failed |
| table alignment dropped to Left | MarkdownModelTest | 2 failed |
| any URL scheme accepted | MarkdownModelTest | 1 failed |
| unclosed emphasis not closed | StreamingMarkdownTest | 5 failed |
| pending table row not flattened | StreamingMarkdownTest | 1 failed |
| unfinished link target not hidden | StreamingMarkdownTest | 1 failed |
| open fence patched as prose | StreamingMarkdownTest | 1 failed |
| planner never calls `context.reply` | LlmPlannerReplyStreamTest | 3 failed |
| task JSON treated as prose | LlmPlannerReplyStreamTest | 8 failed |
| half an escape printed | PartialPlanReplyTest | 1 failed |
| Mika callback gets the delta again | MikaChatModelStreamingTest | 5 failed |
| streamed answer published twice | EngineReplyStreamTest | 2 failed |
| running task not refused (C5) | RetryFromRulesTest | 2 failed |
| a reply may be asked again | RetryFromRulesTest | 1 failed |
| attachments dropped on retry | EngineRetryFromTest | 1 failed |
| retry bypasses the busy rule | EngineRetryFromTest | 4 failed |

Two mutations were re-run: "stop reopens the row" proved that the explicit handle clear in
`stop()`/`restore()`/`reset()` was **dead code** (`sendToken++` already refuses every late snapshot), so it was deleted
instead of covered; the "reply may be asked again" mutation first failed to compile and was re-run in a form that does.

## 4. Facts, inferences, uncertainties

**Facts** (each is a test above):
- The Mika `StreamingChatModel` contract is a snapshot: `mika-loop-core/.../model/ChatModel.kt:15-17` says the
  callback gets "本次请求已生成的可见文字全文". `MikaChatModel` used to pass the piece and `AgentLoop.previewFor`
  assigns the value straight onto the running state, so a delta there would have shown the last fragment only. It
  accumulates per attempt now; `""` publishes nothing (the transport uses `""` for a `role`-only delta).
- The old engine's answer is a field of one JSON document, so streaming it needs the partial-document reader
  (`PartialPlanReply`) rather than a generic Markdown stream.
- `answerOnly` used to append a *second* assistant row for a reply that had already streamed; the rule now lives in
  `publishAssistant`, so both engines and both shapes (reply, clarify) share it.
- C5 does not branch the conversation. The plan says "不删历史" (keep the history): the sentence is appended as a new
  row through `send`, so the earlier answer stays readable — Mika's branch-and-copy exists because its store is
  per-conversation files; this conversation is one row list.

**Inference** (not measured on a device): with a real streaming provider the answer row will now update a few dozen
times per answer. The old engine publishes per transport piece; the Mika path publishes per transport piece too. If
the UI cannot afford that cadence, the throttle already exists (`ThoughtBuffer`, 250 ms) and can be applied to the
answer row the same way; nothing in this diff depends on the higher rate, it only exposes it.

**Uncertainties / not done here:**
- **No gate screenshots.** This task ships no Compose; `appui/…/ui/*` renders nothing yet, so the visual proof is the
  main agent's to take after wiring.
- **Mika `streamReplies` is still off** (`AgentLoop.kt:181`, default `false`). C1's Mika half is wired at the session
  seam (`onVisibleText`), which is independent of that loop flag, because `MikaChatModel` publishes for every visible
  piece it receives. Whether the *loop* also wants `streamReplies = true` (its own `preview` for the running state) is
  a separate decision with a prompt-visible cost: that flag changes what the loop state carries, and the plan asks for
  the row, not the card preview. Left off, flagged for the coordinator.
- **C1 is not exercised against a live provider here** (no key on this machine, and the task forbids the emulator).
  The provider→callback boundary is covered by `MikaChatModelStreamingTest` with a scripted transport, and the
  callback→row boundary by `EngineReplyStreamTest`.
- `PartialPlanReply` is depth-blind on purpose: a nested `reply` (under `plan`) is still the answer text, matching
  `PlannerJson.parse`'s one-level `plan` unwrap.
