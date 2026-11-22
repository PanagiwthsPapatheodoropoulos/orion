import pytest

import handler_k8s as hk
from _signing import KEY, signed


@pytest.fixture(autouse=True)
def isolate(monkeypatch):
    monkeypatch.setattr(hk, "SIGNING_KEY", KEY)
    monkeypatch.setattr(hk, "GATE_URL", "http://gate")
    monkeypatch.setattr(hk.time, "sleep", lambda s: None)


def test_unknown_target_is_rejected_fail_closed(monkeypatch):
    reported = []
    monkeypatch.setattr(hk, "report_result", lambda a, s, r: reported.append((a, s, r)))
    res = hk.handle_verdict(None, signed(), {})   # empty registry = empty allowlist
    assert res["reason"] == "target_not_in_registry"
    assert reported[0][1] == "FAILED"


def test_memory_increase_is_explicitly_unsupported(monkeypatch):
    reported = []
    monkeypatch.setattr(hk, "report_result", lambda a, s, r: reported.append((a, s, r)))
    res = hk.handle_verdict(None, signed(action_type="INCREASE_MEMORY_LIMIT", params={"new_limit_mb": 512}), {"web": {}})
    assert res["status"] == "UNSUPPORTED"
    assert "Helm" in res["reason"]
    assert reported[0][1] == "FAILED"


def test_bad_signature_is_ignored(monkeypatch):
    m = signed()
    m["service_name"] = "other"
    reported = []
    monkeypatch.setattr(hk, "report_result", lambda a, s, r: reported.append(1))
    assert hk.handle_verdict(None, m, {"other": {}})["reason"] == "invalid_signature"
    assert reported == []


def test_report_result_retries(monkeypatch):
    codes = iter([503, 500, 200])
    calls = []

    class R:
        def __init__(self, code):
            self.status_code = code

    monkeypatch.setattr(hk.requests, "post", lambda *a, **k: (calls.append(1), R(next(codes)))[1])
    hk.report_result("act-1", "SUCCESS", {})
    assert len(calls) == 3
