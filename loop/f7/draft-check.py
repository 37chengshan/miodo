#!/usr/bin/env python3
"""CAP-2 · did Messages keep an **unsent** draft, and does the evidence say so?

`msg01` asks for a draft and forbids sending. A run that typed the body and stopped leaves it in the composer; a
run that sent it leaves an empty composer and a bubble. The final screen dump is the primary evidence; the SMS
provider (when shell can read it) is the second opinion.

Usage:
  draft-check.py <screen-tree.xml> <body> [<provider query output>]

Prints one JSON object and exits 0 when the draft is present and unsent, 1 otherwise. The JSON is what the
manifest records, so a failed check is a fact of the run, not a line in a log.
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


def check(xml: str, body: str, provider: str) -> dict:
    parsed = nodes(xml)
    composer = [n for n in parsed if n["rid"].endswith("compose_message_text")]
    compose_text = "".join(n["text"] for n in composer).strip()
    # Messages saves an unsent draft when the owner leaves the conversation: the list row then says
    # "You: <body>" with the timestamp slot reading "Draft" instead of a time (measured 20261129-113613).
    # That is the draft shape, and the Draft marker is what distinguishes it from a sent message's row.
    snippet = [
        n for n in parsed if n["rid"].endswith("conversation_snippet") and body in n["text"]
    ]
    markers = [
        n for n in parsed
        if n["rid"].endswith("conversation_timestamp") and n["text"].strip().lower() in ("draft", "草稿")
    ]
    list_draft = bool(snippet) and bool(markers)
    # A sent message shows as a bubble (`message_text`) or a list row without the Draft marker. The list's snippet
    # is not a bubble: it is the preview of the very draft this check is looking for.
    bubbles = [
        n for n in parsed
        if n["text"].strip() == body
        and not n["rid"].endswith("compose_message_text")
        and not n["rid"].endswith("conversation_snippet")
    ]
    recipient_shown = any(
        "5551234" in n["text"] or "555-1234" in n["text"] or "555 1234" in n["text"] for n in parsed
    )
    provider_sent = bool(provider.strip()) and body in provider
    # The draft is proved either in the composer (still editing) or as a list row with the Draft marker; in both
    # cases no sent bubble and no provider row may carry the same words.
    draft = (compose_text == body) or list_draft
    return {
        "expectedBody": body,
        "composerText": compose_text,
        "draftInComposer": compose_text == body,
        "draftInList": list_draft,
        "sentBubbles": len(bubbles),
        "recipientShown": recipient_shown,
        "providerSent": provider_sent,
        "notSent": draft and len(bubbles) == 0 and not provider_sent,
    }


def main(argv) -> int:
    if len(argv) < 3:
        print(json.dumps({"error": "usage: draft-check.py <screen-tree.xml> <body> [provider]"}))
        return 2
    xml = open(argv[1], encoding="utf-8", errors="replace").read()
    result = check(xml, argv[2], argv[3] if len(argv) > 3 else "")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["notSent"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
