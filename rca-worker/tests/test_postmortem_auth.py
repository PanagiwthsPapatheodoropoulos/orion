import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient


class _Cur:
    def execute(self, *a, **k):
        return self

    def fetchall(self):
        return [("payments", 3, 0.9)]


class _Con:
    def cursor(self):
        return _Cur()


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("ORION_INTERNAL_SHARED_SECRET", "s3cret-value")
    from app import postmortem_api
    postmortem_api._cache.clear()
    monkeypatch.setattr(postmortem_api, "_connection", lambda: _Con())
    app = FastAPI()
    app.include_router(postmortem_api.router, prefix="/api")
    return TestClient(app)


def test_missing_or_wrong_secret_is_rejected(client):
    assert client.get("/api/postmortem/summary").status_code == 403
    assert client.get("/api/postmortem/summary", headers={"X-Orion-Internal-Secret": "nope"}).status_code == 403


def test_correct_secret_is_served(client):
    r = client.get("/api/postmortem/summary", headers={"X-Orion-Internal-Secret": "s3cret-value"})
    assert r.status_code == 200
    assert r.json()[0]["root_cause_service"] == "payments"


def test_unconfigured_secret_fails_closed(client, monkeypatch):
    monkeypatch.delenv("ORION_INTERNAL_SHARED_SECRET")
    assert client.get("/api/postmortem/summary", headers={"X-Orion-Internal-Secret": "x"}).status_code == 503
