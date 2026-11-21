from app.topology_client import TopologyClient


def test_sentinel_is_used_when_configured(monkeypatch):
    seen = {}

    class FakeSentinel:
        def __init__(self, sentinels, **kw):
            seen["sentinels"] = sentinels

        def master_for(self, name, **kw):
            seen["master"] = name
            return object()

    monkeypatch.setattr("redis.sentinel.Sentinel", FakeSentinel)
    monkeypatch.setenv("REDIS_SENTINEL_MASTER", "orion-master")
    monkeypatch.setenv("REDIS_SENTINEL_NODES", "s1:26379, s2:26379")
    TopologyClient()
    assert seen["sentinels"] == [("s1", 26379), ("s2", 26379)]
    assert seen["master"] == "orion-master"


def test_plain_redis_without_sentinel_variables(monkeypatch):
    monkeypatch.delenv("REDIS_SENTINEL_MASTER", raising=False)
    monkeypatch.delenv("REDIS_SENTINEL_NODES", raising=False)
    assert TopologyClient().r.__class__.__name__ == "Redis"
