import json
import time

import pytest

import handler
from _signing import KEY, signed


class FakeContainer:
    def __init__(self, status="running"):
        self.id = "a" * 64
        self.name = "web-1"
        self.labels = {"com.docker.compose.project": "shop"}
        self.status = status
        self.updated = None

    def update(self, **kw):
        self.updated = kw

    def reload(self):
        pass

    def start(self):
        self.status = "running"

    def restart(self, timeout=10):
        self.status = "running"


class FakeClient:
    def __init__(self, container):
        self.containers = self
        self._c = container

    def list(self, all=True, filters=None):
        return [self._c] if "label" in (filters or {}) else []


def boom():
    raise RuntimeError("no docker")


@pytest.fixture(autouse=True)
def isolate(monkeypatch):
    monkeypatch.setattr(handler, "SIGNING_KEY", KEY)
    monkeypatch.setattr(handler, "ALLOWED_TARGETS", set())
    monkeypatch.setattr(handler, "ALLOW_ALL_TARGETS", False)


@pytest.fixture
def reports(monkeypatch):
    calls = []
    monkeypatch.setattr(handler, "report_result_to_gate", lambda aid, status, data: calls.append((aid, status, data)))
    return calls


def test_signature_is_verified_and_tampering_is_detected():
    m = signed()
    assert handler.verify_signature(m, KEY)
    m["parameters_json"] = json.dumps({"new_limit_mb": 999999})
    assert not handler.verify_signature(m, KEY)


def test_unsigned_message_is_never_reported(reports):
    res = handler._handle(boom, {"action_id": "a", "service_name": "web", "action_type": "RESTART_CONTAINER"})
    assert res["reason"] == "invalid_signature"
    assert reports == []


def test_expired_action_fails(reports):
    res = handler._handle(boom, signed(expires_at=int(time.time()) - 1))
    assert res["reason"] == "action_expired"
    assert reports[0][1] == "FAILED"


def test_empty_allowlist_fails_closed(reports):
    res = handler._handle(boom, signed())
    assert res == {"status": "REJECTED", "reason": "target_not_allowlisted", "target": "web"}


def test_allow_all_flag_is_the_only_way_to_open_it(monkeypatch, reports):
    monkeypatch.setattr(handler, "ALLOW_ALL_TARGETS", True)
    assert handler._handle(boom, signed())["reason"].startswith("docker_unreachable")


def test_an_explicit_list_beats_the_flag(monkeypatch, reports):
    monkeypatch.setattr(handler, "ALLOWED_TARGETS", {"api"})
    monkeypatch.setattr(handler, "ALLOW_ALL_TARGETS", True)
    assert handler._handle(boom, signed())["reason"] == "target_not_allowlisted"


def test_memory_limit_is_applied_within_the_ceiling(monkeypatch, reports):
    monkeypatch.setattr(handler, "ALLOWED_TARGETS", {"web"})
    c = FakeContainer(status="exited")
    res = handler._handle(lambda: FakeClient(c), signed(action_type="INCREASE_MEMORY_LIMIT", params={"new_limit_mb": 512}))
    assert res["status"] == "SUCCESS"
    assert c.updated == {"mem_limit": "512m", "memswap_limit": "1024m"}
    assert c.status == "running"   # an OOM-killed container without a restart policy is brought back
    assert reports[-1][1] == "SUCCESS"


def test_memory_limit_above_the_executor_ceiling_is_refused(monkeypatch, reports):
    monkeypatch.setattr(handler, "ALLOWED_TARGETS", {"web"})
    c = FakeContainer()
    res = handler._handle(lambda: FakeClient(c), signed(action_type="INCREASE_MEMORY_LIMIT", params={"new_limit_mb": 999999}))
    assert res["reason"].startswith("memory_limit_out_of_bounds")
    assert c.updated is None


def test_gate_report_is_retried_on_transient_errors(monkeypatch):
    monkeypatch.setattr(handler, "GATE_URL", "http://gate")
    monkeypatch.setattr(handler.time, "sleep", lambda s: None)
    codes = iter([500, 502, 200])
    calls = []

    class R:
        def __init__(self, code):
            self.status_code = code

    monkeypatch.setattr(handler.requests, "post", lambda *a, **k: (calls.append(1), R(next(codes)))[1])
    handler.report_result_to_gate("act-1", "SUCCESS", {})
    assert len(calls) == 3
