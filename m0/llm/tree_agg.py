"""Tree serialization with optional label aggregation for clickable containers.

The accessibility dump is a flat element list (no parent field in production), so a
"descendant" is inferred geometrically: a non-clickable node in the same window whose
bounds are fully inside the clickable's bounds. If synthetic input has a `parent` ref,
true parent/child links are used for the descendant phase; the same-box sibling fallback
then uses non-clickable siblings with contained bounds. Text is never taken from another
clickable, and never from a different window.
"""
from collections import defaultdict


def _bounds(el):
    return tuple(map(int, el["b"].split()))


def _area(b):
    return max(0, b[2] - b[0]) * max(0, b[3] - b[1])


def _inside(inner, outer):
    return (inner[0] >= outer[0] and inner[1] >= outer[1]
            and inner[2] <= outer[2] and inner[3] <= outer[3])


def _own_text(el):
    return (el.get("text") or el.get("desc") or "").replace("\n", " ").strip()


def _ref_id(el):
    rid = (el.get("id") or "").split("/")[-1]
    return rid or ""


def _text_source(el, redacted_ids):
    if el.get("click"):
        return ""  # never take text from another clickable
    rid = _ref_id(el)
    if rid and rid in redacted_ids:
        return ""
    return _own_text(el)


def _dedup(texts):
    seen, out = set(), []
    for text in texts:
        if text and text not in seen:
            seen.add(text)
            out.append(text)
    return out


def _reading_order(items):
    return sorted(items, key=lambda item: (item[0][1], item[0][0]))


def _nearest(items, target):
    cx = (target[0] + target[2]) / 2
    cy = (target[1] + target[3]) / 2

    def key(item):
        b = item[0]
        dx = (b[0] + b[2]) / 2 - cx
        dy = (b[1] + b[3]) / 2 - cy
        return (dx * dx + dy * dy, b[1], b[0])
    return sorted(items, key=key)


def aggregate_label(el, elements, redacted_ids=frozenset()):
    """Return the derived label for a clickable element ('' if nothing usable)."""
    own_b = _bounds(el)
    win = el.get("win")
    by_ref = {e.get("ref"): e for e in elements}
    parent_of = {e.get("ref"): e.get("parent") for e in elements if "parent" in e}
    children = defaultdict(list)
    if parent_of:
        for child in elements:
            p = child.get("parent")
            if p in by_ref:
                children[p].append(child)

    def usable(candidate):
        if candidate is el or candidate.get("win") != win or candidate.get("click"):
            return None
        cb = _bounds(candidate)
        if not _inside(cb, own_b):
            return None
        # Never steal a label that belongs to a nested clickable's subtree.
        for other in elements:
            if (other is el or other is candidate or other.get("win") != win
                    or not other.get("click")):
                continue
            ob = _bounds(other)
            if _inside(ob, own_b) and _inside(cb, ob):
                return None
        text = _text_source(candidate, redacted_ids)
        return (cb, text) if text else None

    descendants = []
    if parent_of:
        stack = list(children.get(el.get("ref"), []))
        seen = set()
        while stack:
            child = stack.pop()
            ref = child.get("ref")
            if ref in seen:
                continue
            seen.add(ref)
            stack.extend(children.get(ref, []))
            item = usable(child)
            if item:
                descendants.append(item)
    else:
        own_area = _area(own_b)
        for candidate in elements:
            item = usable(candidate)
            if item and _area(item[0]) < own_area:
                descendants.append(item)
    labels = _dedup(t for _, t in _reading_order(descendants))
    if labels:
        return " ".join(labels)

    # Same-box sibling fallback: non-clickable siblings with contained bounds.
    siblings = []
    for candidate in elements:
        if parent_of and candidate.get("parent") != el.get("parent"):
            continue
        item = usable(candidate)
        if item:
            siblings.append(item)
    labels = _dedup(t for _, t in _nearest(siblings, own_b))
    return " ".join(labels)


def serialize_rows(elements, redacted_ids=frozenset(), agg=False, max_label=40):
    """Return (bounds_by_ref, rows) with the same default formatting as eval.py."""
    els, rows = {}, []
    for el in elements:
        b = _bounds(el)
        l, t, r, bottom = b
        if r <= l or bottom <= t or r <= 0 or bottom <= 0 or l >= 1260 or t >= 2800:
            continue
        own = _own_text(el)
        rid = _ref_id(el)
        redacted = bool(rid and rid in redacted_ids)
        label = "[已遮挡]" if redacted else own
        if not label and not el.get("click") and not rid:
            continue
        els[el["ref"]] = b
        flags = " ".join(f for f, on in (
            ("click", el.get("click")), ("edit", el.get("edit")), ("scroll", el.get("scroll"))
        ) if on)
        derived = False
        if agg and not label and el.get("click"):
            aggregated = aggregate_label(el, elements, redacted_ids)
            if aggregated:
                label = aggregated
                derived = True
        text = f'text~="{label[:max_label]}"' if derived else f'"{label[:max_label]}"'
        rows.append(
            f'[{el["ref"]}] {el["cls"]} {text}'
            + (f" id={rid}" if rid else "")
            + (f" {flags}" if flags else "")
            + f" box={round(l * 1000 / 1260)},{round(t * 1000 / 2800)},{round(r * 1000 / 1260)},{round(bottom * 1000 / 2800)}"
        )
    return els, rows
