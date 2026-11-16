"""Unit tests for tree label aggregation (no network, synthetic trees only)."""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from tree_agg import serialize_rows


def el(ref, b, text=None, click=False, win=1, parent=None, cls="TextView", desc=None):
    e = {"ref": ref, "win": win, "cls": cls, "b": b, "click": click,
         "edit": False, "scroll": False}
    if text is not None:
        e["text"] = text
    if desc is not None:
        e["desc"] = desc
    if parent is not None:
        e["parent"] = parent
    return e


def rows(elements, agg=True):
    return serialize_rows(elements, agg=agg)[1]


def test_child_label():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 500 100", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 300 80", text="Wi-Fi", parent=1),
    ]
    out = rows(elements)
    assert any('text~="Wi-Fi"' in line for line in out)


def test_same_box_sibling_label():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "50 100 700 200", click=True, parent=0, cls="FrameLayout"),
        # Same-box sibling: non-clickable text with identical bounds.
        el(2, "50 100 700 200", text="睡眠模式", parent=0),
    ]
    out = rows(elements)
    assert any('text~="睡眠模式"' in line for line in out)


def test_same_box_sibling_without_parent():
    # Production dumps are flat; containment must still find the same-box sibling.
    elements = [
        el(1, "50 100 700 200", click=True, cls="FrameLayout"),
        el(2, "50 100 700 200", text="飞行模式"),
    ]
    out = rows(elements)
    assert any('text~="飞行模式"' in line for line in out)


def test_nested_clickables_inner_keeps_own_text():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 800 400", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 300 100", text="Inner", click=True, parent=1, cls="Button"),
        el(3, "400 20 700 100", text="Child", parent=1),
    ]
    out = rows(elements)
    outer = next(line for line in out if line.startswith("[1] "))
    inner = next(line for line in out if line.startswith("[2] "))
    assert 'text~="Child"' in outer
    assert "Inner" not in outer
    assert '"Inner"' in inner
    assert "text~" not in inner


def test_cross_window_exclusion():
    elements = [
        el(0, "0 0 900 500", cls="Root", win=1),
        el(1, "50 100 700 200", click=True, parent=0, win=1, cls="FrameLayout"),
        el(2, "50 100 700 200", text="Other window", parent=0, win=2),
    ]
    out = rows(elements)
    assert not any("text~" in line for line in out)


def test_truncation_at_40_chars():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 800 400", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 700 100", text="x" * 50, parent=1),
    ]
    out = rows(elements)
    line = next(line for line in out if line.startswith("[1] "))
    assert 'text~="' + "x" * 40 + '"' in line


def test_reading_order_and_dedup():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 800 400", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 700 100", text="B", parent=1),
        el(3, "20 200 700 260", text="A", parent=1),
        el(4, "20 300 700 360", text="A", parent=1),
    ]
    out = rows(elements)
    line = next(line for line in out if line.startswith("[1] "))
    assert 'text~="B A"' in line


def test_default_off_has_no_derived_label():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 800 400", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 700 100", text="Wi-Fi", parent=1),
    ]
    out = rows(elements, agg=False)
    assert not any("text~" in line for line in out)


def test_nested_clickable_child_not_stolen_by_outer():
    elements = [
        el(0, "0 0 900 500", cls="Root"),
        el(1, "10 10 800 400", click=True, parent=0, cls="FrameLayout"),
        el(2, "20 20 300 100", click=True, parent=1, cls="Button"),
        el(3, "30 30 200 80", text="InnerChild", parent=2),
    ]
    out = rows(elements)
    outer = next(line for line in out if line.startswith("[1] "))
    inner = next(line for line in out if line.startswith("[2] "))
    assert "text~" not in outer
    assert 'text~="InnerChild"' in inner
