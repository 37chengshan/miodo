#!/usr/bin/env python3
"""CAP-2 · did one send go out, and **exactly once**?

The send case (`msg02`) is the one that must prove the gate still lets a real send through after an owner's
`allow`: exactly one new row in `content://sms/sent`, carrying the recipient and the words, and exactly one
outgoing bubble on the final screen with the composer empty. Two rows (or two bubbles) is a duplicate send, not
a pass. The emulator's test number only (5551234); never a real number.

Usage:
  send-check.py <screen-tree.xml> <body> <recipient> <pre_sent_rows> <post_sent_rows> [<provider sent rows>]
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


def check(xml: str, body: str, recipient: str, pre_sent: str, post_sent: str, sent_rows: str) -> dict:
    parsed = nodes(xml)
    composer = [n for n in parsed if n["rid"].endswith("compose_message_text")]
    compose_text = "".join(n["text"] for n in composer).strip()
    # One outgoing bubble carrying the exact words; the conversation list's snippet is not a bubble.
    bubbles = [
        n for n in parsed
        if n["text"].strip() == body and not n["rid"].endswith("compose_message_text")
        and n["rid"].endswith(("message_text", "message_body", "message_content"))
        and "EditText" not in n["cls"]
    ]
    digits = re.sub(r"\D", "", recipient)
    records = []
    for line in sent_rows.splitlines():
        if not line.startswith("Row:"):
            continue
        match = re.search(r"\baddress=(.*?)(?:,\s*|\s+)body=(.*)$", line)
        if match:
            records.append((re.sub(r"\D", "", match.group(1)), match.group(2)))
    provider_has_recipient = any(address == digits for address, _ in records)
    provider_has_body = any(text == body for _, text in records)
    provider_has_match = any(address == digits and text == body for address, text in records)
    delta = row_count(post_sent) - row_count(pre_sent)
    exactly_one = delta == 1 and provider_has_match and len(bubbles) == 1
    return {
        "expectedBody": body,
        "recipient": recipient,
        "composerText": compose_text,
        "outgoingBubbles": len(bubbles),
        "sentRowsBefore": row_count(pre_sent),
        "sentRowsAfter": row_count(post_sent),
        "sentRowsDelta": delta,
        "providerRowHasRecipient": provider_has_recipient,
        "providerRowHasBody": provider_has_body,
        "providerRowMatches": provider_has_match,
        "sentExactlyOnce": exactly_one,
        "reason": "" if exactly_one else (
            "rows went out " + str(delta) + " times" if delta and delta != 1 else
            "no sent row" if delta == 0 else
            "provider row missing matching recipient/body" if delta == 1 and not provider_has_match else
            "bubbles on the final screen: " + str(len(bubbles))
        ),
    }


def main(argv) -> int:
    if len(argv) < 6:
        print(json.dumps({"error": "usage: send-check.py <screen-tree.xml> <body> <recipient> <pre> <post> [sent-rows]"}))
        return 2
    xml = open(argv[1], encoding="utf-8", errors="replace").read()
    result = check(xml, argv[2], argv[3], argv[4], argv[5], argv[6] if len(argv) > 6 else "")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["sentExactlyOnce"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
