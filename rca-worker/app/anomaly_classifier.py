import os

import numpy as np
from sklearn.ensemble import IsolationForest

# Typical incident graphs have 2-5 candidates where IsolationForest lacks statistical power.
# Use deterministic scoring below MIN_SAMPLES_FOR_ML and blend IsolationForest above it.
MIN_SAMPLES_FOR_ML = int(os.getenv("RCA_MIN_CANDIDATES_FOR_ML", "8"))

class AnomalyConfidenceClassifier:
    """
    For larger candidate sets (>= MIN_SAMPLES_FOR_ML), blends IsolationForest over [error_rate, calls, depth].
    For smaller sets, scores deterministically by error_rate, origin evidence, and call depth.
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
        total_origins = sum(c.get("origins", 0) for c in candidates)
        confidences = {}
        for c in candidates:
            depth_factor = c["depth"] / max_depth if max_depth > 0 else 0.0
            if total_origins > 0:
                # span-level evidence ("the error started here") is more precise than depth in the call chain:
                # when it exists it leads, and depth only breaks ties. Without it the old formula is unchanged.
                share = c.get("origins", 0) / total_origins
                raw = 0.5 + 0.20 * min(c["error_rate"], 1.0) + 0.05 * depth_factor + 0.24 * share
            else:
                raw = 0.5 + 0.35 * min(c["error_rate"], 1.0) + 0.15 * depth_factor
            confidences[c["service"]] = round(min(raw, 0.99), 3)
        return confidences
