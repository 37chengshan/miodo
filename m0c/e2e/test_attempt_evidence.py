import json
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_e2e


def test_exception_after_effect_preserves_sent_and_stages():
    journal = [
        {"stage": "intent"},
        {"stage": "approval_requested"},
        {"stage": "authorized"},
        {"stage": "dispatched"},
    ]
    sent = [{"to": "x", "body": "b", "ts": 1}]
    result = run_e2e.exception_result("E9", RuntimeError("no recovery"), journal, sent)
    assert result["pass"] is False
    assert result["sent"] == 1, "exception must not rewrite sent to zero"
    assert "dispatched" in result["stages"], "exception must retain journal stages"
    assert result["attemptEvidence"]["sent"] == sent


if __name__ == "__main__":
    test_exception_after_effect_preserves_sent_and_stages()
    print("R3 evidence-preservation PASS")
