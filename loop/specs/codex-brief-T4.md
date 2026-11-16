You are a READ-ONLY cross-reviewer for repo /Users/cc/code/pocket-agent (branch loop/m0d, HEAD 4639275). Do not edit any file. Report back with orchestration worker_done.

## What we want (one line)
An adversarial review of the M0-D spike: the LLM protocol adapter contract + conformance oracle + the hand-written OkHttp client, and whether the decision "use the hand-written OkHttp client, not openai-java" is sound.

## Why (intent)
This adapter becomes the only path between an Android phone-control agent and the model provider. Failures here mean duplicated physical actions (e.g. sending a message twice), leaked credentials, or the agent treating an unparsed/unknown reply as success. We want the oracle to catch those classes, not just pass.

## Known trade-offs — please do not re-argue these
- One provider family only (OpenAI-compatible Chat Completions; DeepSeek v4.1 flash via a local proxy). Multi-provider is out of scope.
- Blocking API (no coroutines) is deliberate. org.json is used because Android ships it (0 APK bytes).
- Reasoning text is not replayed to the server (recording showed the server accepts its absence).
- Retry policy constants in the contract are deliberate.

## Please focus on (paths are an allowlist — read ONLY these)
- m0/llm/jvm/contract/** ; m0/llm/jvm/conformance/** (cases.json + runner) ; m0/llm/fixtures/** ; m0/llm/jvm/okhttp/** ; m0/llm/jvm/sdk/NOTES.md ; m0/llm/apk-size/NOTES.md ; m0/findings.md sections titled "M0-D" ; loop/LOOP.md
- DO NOT read m0/out/ (private device screenshots), m0/llm/results/, any local.properties, or anything outside the repo.
1. Attack the ORACLE itself: which realistic server/network behaviours would still pass all 31 cases yet break the agent? Propose concrete new cases (fixture bytes + expected result).
2. Attack the OkHttp client: concurrency of cancel vs completion, interrupt handling, thread leaks, partial UTF-8 across chunks, huge lines, Retry-After formats, deadline arithmetic, error mapping holes, anything that can turn into a silent success.
3. Is the SDK-vs-handwritten decision justified by the evidence? What evidence is missing?

## Freedom
You may reject the question's framing. Give >= 3 approaches/risks we have NOT listed, each with the cheapest experiment that would falsify it. Include a pre-mortem (most likely way this adapter causes a production incident + early signal), a red-team ("if you were an attacker controlling screen text or the network, how do you win"), and "what would you do if you owned this". Separate facts / inferences / uncertainty, give rough probabilities for key judgments. Keep the report under ~1200 words, ordered by severity, each finding with file:line.