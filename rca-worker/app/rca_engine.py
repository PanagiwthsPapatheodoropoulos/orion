import os
import re
import time
from datetime import datetime, timezone

import networkx as nx

from app.anomaly_classifier import AnomalyConfidenceClassifier
from app.topology_client import TopologyClient


class RcaEngine:
    def __init__(self, topology_client: TopologyClient):
        self.topology_client = topology_client
        self.classifier = AnomalyConfidenceClassifier()

    def analyze(self, trigger_service: str, policy: dict | None = None) -> dict:
        graph_data = self.topology_client.build_graph()
        G = nx.DiGraph()
        for src, edges in graph_data.items():
            for edge in edges:
                G.add_edge(src, edge["target"])

        depth_map = {trigger_service: 0}
        if trigger_service in G:
            depth_map.update(nx.single_source_shortest_path_length(G, trigger_service))
        candidate_nodes = list(depth_map)

        anomaly_map = self.topology_client.get_service_anomalies_batched(
            candidate_nodes, (policy or {}).get("anomalyMinSamples"))

        anomalous_candidates = [
            {"service": svc, "error_rate": a["error_rate"], "calls": a["calls"], "depth": depth_map[svc],
             "origins": a.get("origins", 0)}
            for svc in candidate_nodes
            if (a := anomaly_map.get(svc)) and a.get("is_anomalous", False)
        ]
        if not anomalous_candidates:
            t = anomaly_map.get(trigger_service, {})
            anomalous_candidates = [{
                "service": trigger_service, "error_rate": t.get("error_rate", 0.0),
                "calls": t.get("calls", 0), "depth": 0, "origins": t.get("origins", 0),
            }]

        confidences = self.classifier.score(anomalous_candidates)
        root_cause = max(confidences, key=confidences.get)
        confidence = confidences[root_cause]
        impacted = sorted({c["service"] for c in anomalous_candidates} | {trigger_service})

        if anomaly_map.get(root_cause, {}).get("kind", "svc") == "edge":
            action = {"action": "NO_ACTION", "target": root_cause, "parameters": {},
                      "rationale": f"{root_cause} is an external dependency (no own telemetry); manual intervention required"}
        else:
            action = self._infra_action(root_cause, policy or {})

        window = max(60, int(os.getenv("RCA_INCIDENT_WINDOW_SECONDS", "300")))   # how long one outage keeps one incident id
        bucket_ts = int(time.time() // window) * window
        # The Java API only accepts [A-Za-z0-9_-]{1,64}; peers like "api.stripe.com" used to produce unresolvable ids
        safe = re.sub(r"[^A-Za-z0-9_-]", "_", root_cause)[:40]
        incident_id = f"inc-{safe}-{bucket_ts}"

        return {
            "incident_id": incident_id,
            "trigger_service": trigger_service,
            "root_cause_service": root_cause,
            "confidence": confidence,
            "impacted_services": impacted,
            "summary": f"Identified cascading failure rooted at {root_cause} (affecting {trigger_service})",
            "created_at": datetime.now(timezone.utc).isoformat(),
            "status": "OPEN",
            "recommended_action": action,
        }

    def _infra_action(self, root_cause: str, policy: dict) -> dict:
        diag = self.topology_client.get_service_diagnostics(root_cause) or {}
        verdict = diag.get("diagnosis")

        def no_action(why: str) -> dict:
            return {"action": "NO_ACTION", "target": root_cause, "parameters": {}, "rationale": why}

        if verdict == "OOM_KILLED" or diag.get("oom_killed") is True:
            if diag.get("platform") == "kubernetes":
                return no_action(f"{root_cause} was OOMKilled. Raise resources.limits.memory in its Helm values/manifest "
                                 "(see the Findings tab); ORION never patches live Deployments.")
            curr = int(diag.get("current_memory_limit_mb") or 0)
            if curr <= 0:
                return no_action(f"{root_cause} was OOM-killed but has no container memory limit (host memory exhausted); "
                                 "nothing safe to raise automatically.")
            # the Gate's live policy wins; the env values are only the fallback when the Gate cannot be reached
            pct = float(policy.get("maxMemoryIncreasePercent") or os.getenv("RCA_MEMORY_INCREASE_PERCENT", "20"))
            cap = int(policy.get("maxMemoryLimitMb") or os.getenv("RCA_MAX_MEMORY_LIMIT_MB", "2048"))
            new = min(max(curr + 1, int(curr * (1 + pct / 100))), cap)
            if new <= curr:
                return no_action(f"{root_cause} was OOM-killed but is already at the {cap} MB policy ceiling; raise it manually.")
            return {
                "action": "INCREASE_MEMORY_LIMIT", "target": root_cause,
                "parameters": {"container_id": diag.get("container_id") or root_cause,
                               "current_limit_mb": curr, "new_limit_mb": new},
                "rationale": f"Container was OOM-killed (exit code {diag.get('exit_code')}). Raising limit {curr}MB -> {new}MB (+{round((new - curr) * 100 / curr)}%).",
            }
        if verdict == "CRASH_LOOP":
            return {
                "action": "RESTART_CONTAINER", "target": root_cause,
                "parameters": {"container_id": diag.get("container_id") or root_cause,
                               "current_status": diag.get("status", "unknown"),
                               "current_restart_count": diag.get("restart_count", 0)},
                "rationale": f"Container crash/anomaly detected on {root_cause} "
                             f"(status={diag.get('status')}, restarts={diag.get('restart_count')})",
            }
        return no_action(f"{root_cause} is {diag.get('status', 'unknown')} and not crash-looping (or is not a managed "
                         "container), so a restart would not help. Check the Findings tab for code-level causes "
                         "(slow queries, N+1, swallowed errors).")
