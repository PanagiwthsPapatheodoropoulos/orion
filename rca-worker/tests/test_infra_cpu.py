from app.infra_detector import InfraDetector


def _stats(periods, throttled):
    return {"cpu_stats": {"throttling_data": {"periods": periods, "throttled_periods": throttled}}}


def test_cpu_throttling_needs_a_sustained_baseline(monkeypatch):
    d = InfraDetector()
    reported = []
    monkeypatch.setattr(d, "_report", lambda *a, **k: reported.append(a[0]))
    p = t = 0
    for _ in range(5):
        p += 100
        t += 60                                   # 60 % of the periods throttled on every scan
        d._check_cpu("c1", "svc", "svc-1", {}, _stats(p, t), 0.5)
    assert reported == ["CPU_THROTTLING", "CPU_THROTTLING"]   # scan 1 = baseline, scans 2-3 = warm-up


def test_idle_container_gives_no_verdict(monkeypatch):
    d = InfraDetector()
    reported = []
    monkeypatch.setattr(d, "_report", lambda *a, **k: reported.append(a[0]))
    for _ in range(6):
        d._check_cpu("c1", "svc", "svc-1", {}, _stats(100, 90), 0.5)   # counters never move
    assert reported == []
