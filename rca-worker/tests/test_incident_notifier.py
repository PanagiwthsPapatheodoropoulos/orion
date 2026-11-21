from app.incident_notifier import IncidentNotifier


class R:
    def __init__(self, code):
        self.status_code = code


def _notifier(monkeypatch, codes):
    monkeypatch.setenv("ORION_INTERNAL_SHARED_SECRET", "x")
    monkeypatch.setattr("app.incident_notifier.time.sleep", lambda s: None)
    n = IncidentNotifier()
    it, calls = iter(codes), []
    n.session.post = lambda *a, **k: (calls.append(1), R(next(it)))[1]
    return n, calls


def test_transient_5xx_is_retried_until_it_succeeds(monkeypatch):
    n, calls = _notifier(monkeypatch, [503, 502, 200])
    n.notify({"incident_id": "i1"})
    assert len(calls) == 3


def test_client_errors_are_not_retried(monkeypatch):
    n, calls = _notifier(monkeypatch, [403, 200])
    n.notify({"incident_id": "i1"})
    assert len(calls) == 1
