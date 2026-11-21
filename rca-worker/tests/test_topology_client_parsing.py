from types import SimpleNamespace

from app.topology_client import TopologyClient


def test_aggregate_skips_corrupt_fields():
    out = TopologyClient._aggregate([{
        "svc|c": "5", "svc|e": "oops", "svc|h2": "3", "svc|hx": "1", "svc|h-1": "9", "|c": "1", "svc|": "1",
    }])
    assert out["svc"]["c"] == 5
    assert out["svc"]["e"] == 0
    assert out["svc"]["h"] == {2: 3}


def test_bounds_and_thresholds_survive_corruption():
    t = TopologyClient()
    t.r = SimpleNamespace(get=lambda k: "5,10,x")
    assert t._bounds() == []
    t.r = SimpleNamespace(hgetall=lambda k: {"__default__": "oops", "a": "0.1,500,60", "b": "x,y"})
    thr = t._thresholds()
    assert thr("a") == (0.1, 500.0)
    assert thr("b") == (t.default_error_rate, t.default_p99_ms)
