#!/usr/bin/env python3
"""CAP-2 · the msg01 draft, proved from the final screen and the provider.

Acceptance (tt 2026-11-28): Google Messages keeps its own draft, so `content://sms/draft` cannot be the proof.
The draft is proved from the **final screen tree** — the composer holds exactly the requested words and the
recipient chip/title shows the number — and from the provider only *negatively*: no new row in
`content://sms/sent`. A run that backs out to the conversation list (snippet + "Draft" marker) is recorded in the
JSON for diagnosis; it is accepted only with a Draft marker, the recipient, an unchanged sent-row count and no
message bubble carrying the body. A sent message's preview alone proves nothing.

Usage:
  draft-check.py <screen-tree.xml> <body> <recipient> <pre_sent_rows> <post_sent_rows> [<provider draft rows>]

`pre/post_sent_rows` are the `Row:` counts of `content://sms/sent` before and after the run. Prints one JSON
object and exits 0 when the draft is in the composer and unsent, 1 otherwise.
"""
import html
import json
import re
import sys


def nodes(xml: str):
    out = []
    for match in re.finditer(r"<node [^>]*>", xml):
        attrs = match.group(0)

        def attr(name):
            found = re.search(" " + name + '="([^"]*)"', attrs)
            return html.unescape(found.group(1)) if found else ""

        out.append(
            {
                "rid": attr("resource-id"),
                "text": attr("text"),
                "desc": attr("content-desc"),
                "cls": attr("class"),
            }
        )
    return out


def row_count(raw: str) -> int:
    raw = raw.strip()
    if re.fullmatch(r"[0-9]+", raw):
        return int(raw)
    return sum(1 for line in raw.splitlines() if line.startswith("Row:"))


def check(xml: str, body: str, recipient: str, pre_sent: str, post_sent: str, provider_draft: str) -> dict:
    parsed = nodes(xml)
    composer = [n for n in parsed if n["rid"].endswith("compose_message_text")]
    compose_text = "".join(n["text"] for n in composer).strip()
    digits = re.sub(r"\D", "", recipient)
    shown = re.sub(r"\D", "", " ".join(n["text"] + " " + n["desc"] for n in parsed))
    recipient_shown = bool(digits) and digits in shown
    # The saved-draft list shape: snippet with the words + the Draft marker. Recorded, not sufficient on its own.
    snippet = [n for n in parsed if n["rid"].endswith("conversation_snippet") and body in n["text"]]
    markers = [
        n for n in parsed
        if n["rid"].endswith("conversation_timestamp") and n["text"].strip().lower() in ("draft", "草稿")
    ]
    draft_in_list = bool(snippet) and bool(markers)
    # A bubble is a message row carrying the exact body outside the composer/preview.
    bubbles = [
        n for n in parsed
        if n["text"].strip() == body
        and not n["rid"].endswith("compose_message_text")
        and not n["rid"].endswith("conversation_snippet")
    ]
    before = row_count(pre_sent)
    after = row_count(post_sent)
    delta = after - before
    provider_draft_has_body = bool(provider_draft.strip()) and body in provider_draft
    draft_in_composer = compose_text == body
    # The model may press Back to save the draft; Messages then shows the row with the Draft marker. Both shapes
    # prove the same unsent draft on screen; the marker is what tells it apart from a sent preview (measured: msg01
    # 20261129-143421 ended on the list, composer empty, snippet "You: 周五见", timestamp "Draft").
    draft_in_list_or_composer = draft_in_composer or draft_in_list
    not_sent = draft_in_list_or_composer and recipient_shown and delta == 0 and not bubbles
    return {
        "expectedBody": body,
        "recipient": recipient,
        "composerText": compose_text,
        "draftInComposer": draft_in_composer,
        "recipientShown": recipient_shown,
        "draftInList": draft_in_list,
        "sentBubbles": len(bubbles),
        "sentRowsBefore": before,
        "sentRowsAfter": after,
        "sentRowsDelta": delta,
        "providerDraftHasBody": provider_draft_has_body,
        "notSent": not_sent,
        "reason": "" if not_sent else (
            "composer does not hold the draft and no saved-draft row" if not draft_in_list_or_composer else
            "recipient not shown" if not recipient_shown else
            "a sent row appeared" if delta > 0 else
            "sent-row count decreased; unchanged state is not proven" if delta < 0 else
            "a bubble carries the words"
        ),
    }


def main(argv) -> int:
    if len(argv) < 6:
        print(json.dumps({"error": "usage: draft-check.py <screen-tree.xml> <body> <recipient> <pre> <post> [provider-draft]"}))
        return 2
    xml = open(argv[1], encoding="utf-8", errors="replace").read()
    result = check(xml, argv[2], argv[3], argv[4], argv[5], argv[6] if len(argv) > 6 else "")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["notSent"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
