from app.anomaly_classifier import AnomalyConfidenceClassifier


def _pick(candidates):
    scores = AnomalyConfidenceClassifier().score(candidates)
    return max(scores, key=scores.get)


def test_origin_evidence_beats_the_deepest_service():
    # payments is deepest and fails most, but the traces say the error STARTS in orders
    assert _pick([
        {"service": "gateway", "error_rate": 0.1, "calls": 100, "depth": 0, "origins": 0},
        {"service": "orders", "error_rate": 0.3, "calls": 100, "depth": 1, "origins": 30},
        {"service": "payments", "error_rate": 0.5, "calls": 100, "depth": 2, "origins": 0},
    ]) == "orders"


def test_without_origin_data_the_old_ranking_is_unchanged():
    assert _pick([
        {"service": "gateway", "error_rate": 0.1, "calls": 100, "depth": 0},
        {"service": "orders", "error_rate": 0.3, "calls": 100, "depth": 1},
        {"service": "payments", "error_rate": 0.5, "calls": 100, "depth": 2},
    ]) == "payments"
