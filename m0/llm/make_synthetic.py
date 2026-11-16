#!/usr/bin/env python3
"""Generate hand-broken SSE / JSON fixtures for the M0-D conformance suite (deterministic)."""
import json, pathlib
D = pathlib.Path(__file__).parent / "fixtures" / "synthetic"
D.mkdir(parents=True, exist_ok=True)
M = "Opendsign/deepseek-v4.1-flash-eco"
def ch(delta=None, finish=None, usage=None, cid="x"):
    c = {"index": 0, "delta": delta or {}}
    if finish: c["finish_reason"] = finish
    return "data: " + json.dumps({"id": cid, "object": "chat.completion.chunk", "choices": [c], "usage": usage, "model": M}, ensure_ascii=False) + "\n\n"
U = {"prompt_tokens": 100, "completion_tokens": 20, "prompt_tokens_details": {"cached_tokens": 64}, "completion_tokens_details": {"reasoning_tokens": 5}}
DONE = "data: [DONE]\n\n"
f = {}
# two tool calls, interleaved, arguments split mid-token and mid-UTF8-character boundary is irrelevant at text level
f["multi-toolcall.sse"] = (ch({"role": "assistant"}) + ch({"reasoning": "two taps"}) +
    ch({"tool_calls": [{"index": 0, "id": "call_a", "type": "function", "function": {"name": "tap", "arguments": ""}}]}) +
    ch({"tool_calls": [{"index": 0, "function": {"arguments": "{\"ref\": 1"}}]}) +
    ch({"tool_calls": [{"index": 1, "id": "call_b", "type": "function", "function": {"name": "tap_xy", "arguments": "{\"x\": 50"}}]}) +
    ch({"tool_calls": [{"index": 0, "function": {"arguments": "29, \"why\": \"搜索\"}"}}]}) +
    ch({"tool_calls": [{"index": 1, "function": {"arguments": "0, \"y\": 120}"}}]}) +
    ch(finish="tool_calls", usage=U) + DONE)
f["bad-args.sse"] = (ch({"tool_calls": [{"index": 0, "id": "call_a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\": 12"}}]}) + ch(finish="tool_calls", usage=U) + DONE)
f["bad-chunk.sse"] = ch({"content": "hi"}) + "data: {\"id\": \"x\", \"choices\": [{\"index\": 0, \"delta\": {\"content\": \"oops\"\n\n" + ch(finish="stop") + DONE
f["empty.sse"] = ch({"role": "assistant"}) + ch(finish="stop", usage=U) + DONE
f["no-choices.sse"] = "data: " + json.dumps({"id": "x", "choices": [], "usage": U}) + "\n\n" + DONE
f["cut.sse"] = ch({"content": "已点击搜"})  # then EOF, no finish_reason
f["unknown-stop.sse"] = ch({"content": "hm"}) + ch(finish="weird_new_reason", usage=U) + DONE
f["length.sse"] = ch({"content": "很长的回答"}) + ch(finish="length", usage=U) + DONE
f["finish-no-done.sse"] = ch({"content": "ok"}) + ch(finish="stop", usage=U)  # EOF without [DONE]: success
f["comments-and-keepalive.sse"] = ": keep-alive\n\n" + ch({"content": "a"}) + "\n\n: ping\n\n" + ch({"content": "b"}) + ch(finish="stop") + DONE
f["crlf.sse"] = (ch({"content": "x"}) + ch(finish="stop", usage=U) + DONE).replace("\n", "\r\n")
f["error-400.json"] = json.dumps({"error": {"message": "Invalid image", "type": "invalid_request_error", "code": "invalid_image"}})
f["nonstream-no-content.json"] = json.dumps({"id": "x", "object": "chat.completion", "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant"}}], "usage": U})
f["nonstream-text.json"] = json.dumps({"id": "x", "object": "chat.completion", "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": "好的", "reasoning_content": "think"}}], "usage": U}, ensure_ascii=False)
# standard OpenAI include_usage form: finish chunk without usage, then a choices:[] chunk carrying usage
f["usage-tail.sse"] = ch({"content": "ok"}) + ch(finish="stop") + "data: " + json.dumps({"id": "x", "object": "chat.completion.chunk", "choices": [], "usage": U}) + "\n\n" + DONE
# observed in M0-D eval (D3): non-stream reply with text but finish_reason null
f["nonstream-null-finish.json"] = json.dumps({"id": "x", "object": "chat.completion", "choices": [{"index": 0, "finish_reason": None, "message": {"role": "assistant", "content": "我会点击搜索栏。"}}], "usage": U}, ensure_ascii=False)
# ---- oracle v3 (Codex review 2026-11-16) ----
def raw(obj):
    return "data: " + json.dumps(obj, ensure_ascii=False) + "\n\n"
f["v3-id-change.sse"] = raw({"choices": [{"index": 0, "delta": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\":129}"}}]}}]}) + raw({"choices": [{"index": 0, "delta": {"tool_calls": [{"index": 0, "id": "b", "function": {"name": "tap_xy"}}]}, "finish_reason": "tool_calls"}]}) + DONE
f["v3-dup-id.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\":129}"}}, {"index": 1, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\":129}"}}]}}]})
f["v3-bad-index.sse"] = raw({"choices": [{"index": 0, "delta": {"tool_calls": [{"index": -1, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{}"}}]}}]}) + ch(finish="tool_calls") + DONE
f["v3-missing-index.sse"] = raw({"choices": [{"index": 0, "delta": {"tool_calls": [{"id": "a", "type": "function", "function": {"name": "tap", "arguments": "{}"}}]}}]}) + raw({"choices": [{"index": 0, "delta": {"tool_calls": [{"id": "b", "type": "function", "function": {"name": "tap", "arguments": "{}"}}]}}]}) + ch(finish="tool_calls") + DONE
f["v3-late-error.sse"] = raw({"choices": [{"index": 0, "delta": {"content": "ok"}, "finish_reason": "stop"}]}) + raw({"error": {"message": "upstream aborted", "code": "upstream_error"}}) + DONE
f["v3-after-finish.sse"] = raw({"choices": [{"index": 0, "delta": {"content": "ok"}, "finish_reason": "stop"}]}) + raw({"choices": [{"index": 0, "delta": {"content": "THIS MUST NOT BE APPENDED"}}]}) + DONE
f["v3-wrong-type.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "stop", "message": {"content": []}}]})
f["v3-object-args.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": {"ref": 129}}}]}}]})
f["v3-trailing-args.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\":129} GARBAGE"}}]}}]})
f["v3-dupkey-args.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{\"ref\":129,\"ref\":131}"}}]}}]})
f["v3-sloppy-args.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": "{ref: 'x' /* c */}"}}]}}]})
f["v3-utf8-ok.sse"] = raw({"choices": [{"index": 0, "delta": {"content": "搜😀"}, "finish_reason": "stop"}]}) + DONE
f["v3-finish-then-drop.sse"] = raw({"choices": [{"index": 0, "delta": {"content": "ok"}, "finish_reason": "stop"}]})
f["v3-nonstream-ok.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "stop", "message": {"content": "ok"}}]})
for k, v in f.items():
    (D / k).write_text(v)
# ---- oracle v4 (Codex round 2): whole-envelope strictness ----
f["v4-nonstream-trailing.json"] = json.dumps({"choices": [{"index": 0, "finish_reason": "stop", "message": {"content": "ok"}}]}) + "GARBAGE"
f["v4-nonstream-dupkey.json"] = '{"choices":[{"index":0,"finish_reason":"stop","message":{"content":"ok"}}],"choices":[]}'
f["v4-nonstream-singlequote.json"] = "{'choices':[{'index':0,'finish_reason':'stop','message':{'content':'ok'}}]}"
f["v4-sse-event-trailing.sse"] = "data: " + json.dumps({"choices": [{"index": 0, "delta": {"content": "ok"}, "finish_reason": "stop"}]}) + " GARBAGE\n\n" + DONE
f["v4-sse-event-dupkey.sse"] = 'data: {"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}],"choices":[]}\n\n' + DONE
for k, v in f.items():
    if k.startswith("v4-"):
        (D / k).write_text(v)
# binary fixtures
(D / "v3-utf8-invalid.sse").write_bytes(("data: " + json.dumps({"choices": [{"index": 0, "delta": {"content": "X"}, "finish_reason": "stop"}]}) + "\n\n" + DONE).encode().replace(b'"X"', b'"\xff"'))
(D / "v3-oversized-line.sse").write_bytes(b": " + b"x" * (1024 * 1024 + 1) + b"\n\n" + (ch({"content": "ok"}) + ch(finish="stop") + DONE).encode())
big = "{\"t\":\"" + "a" * (64 * 1024 + 1) + "\"}"
(D / "v3-oversized-args.json").write_text(json.dumps({"choices": [{"index": 0, "finish_reason": "tool_calls", "message": {"tool_calls": [{"index": 0, "id": "a", "type": "function", "function": {"name": "tap", "arguments": big}}]}}]}))
print(sorted(f))
