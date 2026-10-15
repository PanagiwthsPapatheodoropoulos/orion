from dataclasses import dataclass
from datetime import datetime
from typing import Literal

@dataclass(frozen=True)
class AnomalyEvent:
    service_name: str
    anomaly_type: Literal["ERROR_RATE", "LATENCY_P99"]
    observed_value: float
    threshold_value: float
    timestamp: datetime
    total_requests: int = 0
    error_count: int = 0

@dataclass(frozen=True)
class RemediationRecommendation:
    action_type: Literal["RESTART_CONTAINER", "FLUSH_CONNECTION_POOL", "SCALE_REPLICAS", "NO_ACTION"]
    target_service: str
    rationale: str
    confidence: float
