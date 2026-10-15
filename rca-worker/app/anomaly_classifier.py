import os

import numpy as np
from sklearn.ensemble import IsolationForest

# Ένα incident graph έχει τυπικά 2-5 candidates· IsolationForest σε τόσο λίγα σημεία δεν έχει στατιστικό νόημα.
# Το ML ενεργοποιείται μόνο με >= MIN_SAMPLES_FOR_ML candidates· αλλιώς ρητός, ντετερμινιστικός τύπος.
MIN_SAMPLES_FOR_ML = int(os.getenv("RCA_MIN_CANDIDATES_FOR_ML", "8"))

class AnomalyConfidenceClassifier:
    """
    Μεγάλα σύνολα (>= MIN_SAMPLES_FOR_ML): IsolationForest πάνω σε [error_rate, calls, depth].
    Μικρά σύνολα: σταθμισμένος τύπος — μεγαλύτερο error_rate και μεγαλύτερο depth (πιο βαθιά στην
    αλυσίδα εξαρτήσεων, πιο μακριά από το trigger που απλά παρατήρησε το σύμπτωμα) αυξάνουν το confidence.
    Σημείωση: το ranking βασίζεται σε error_rate+depth· ένα latency-only cascade θα εντοπιστεί ως anomalous
    (μέσω p99) αλλά θα ranked κυρίως από το depth.
    """
    def __init__(self):
        self.model = IsolationForest(n_estimators=100, contamination=0.3, random_state=42)

    def score(self, candidates: list[dict]) -> dict[str, float]:
        if len(candidates) < MIN_SAMPLES_FOR_ML:
            return self._heuristic_score(candidates)

        heuristic = self._heuristic_score(candidates)
        X = np.array([[c["error_rate"], c["calls"], c["depth"]] for c in candidates])
        self.model.fit(X)
        raw_scores = self.model.decision_function(X)

        min_s, max_s = raw_scores.min(), raw_scores.max()
        span = (max_s - min_s) or 1.0
        confidences = {}
        for c, s in zip(candidates, raw_scores):
            outlier = 1.0 - ((s - min_s) / span)          # 1.0 = most isolated candidate
            # "unusual" is not "guilty": error rate + depth keep the lead, the forest breaks ties
            blended = 0.8 * heuristic[c["service"]] + 0.2 * (0.5 + 0.49 * outlier)
            confidences[c["service"]] = round(min(blended, 0.99), 3)
        return confidences

    def _heuristic_score(self, candidates: list[dict]) -> dict[str, float]:
        max_depth = max((c["depth"] for c in candidates), default=0) or 1
        confidences = {}
        for c in candidates:
            depth_factor = c["depth"] / max_depth if max_depth > 0 else 0.0
            raw = 0.5 + 0.35 * min(c["error_rate"], 1.0) + 0.15 * depth_factor
            confidences[c["service"]] = round(min(raw, 0.99), 3)
        return confidences
