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
for k, v in f.items():
    (D / k).write_text(v)
print(sorted(f))
