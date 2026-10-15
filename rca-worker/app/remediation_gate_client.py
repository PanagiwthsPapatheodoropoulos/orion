import json
import logging
import os
import requests

logger = logging.getLogger("orion.remediation_gate_client")


class RemediationGateClient:
    """
    Submits remediation proposals to the Java Remediation Gate via internal HTTP API.
    Does NOT publish directly to SNS, delegating Policy-as-Code checks,
    tamper-evident hash ledger recording, and HMAC signing to ingestion-core (§6.15).
    """
    def __init__(self, gate_url: str = None, shared_secret: str = None):
        self.gate_url = (gate_url or os.getenv("REMEDIATION_GATE_URL", "http://ingestion-core:8080")).rstrip("/")
        self.shared_secret = shared_secret or os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
        self.timeout = float(os.getenv("REMEDIATION_GATE_TIMEOUT_SECONDS", "5.0"))

    def propose_remediation(self, verdict: dict) -> dict:
        action = verdict.get("recommended_action", {})
        if not action or action.get("action") == "NO_ACTION":
            return {"status": "SKIPPED", "reason": "No action recommended"}

        url = f"{self.gate_url}/api/remediation/internal/propose"
        headers = {
            "Content-Type": "application/json",
            "X-Orion-Internal-Secret": self.shared_secret,
        }
        payload = {
            "incident_id": verdict["incident_id"],
            "service_name": verdict["root_cause_service"],
            "action_type": action["action"],
            "parameters": action.get("parameters", {}),
        }

        try:
            resp = requests.post(url, json=payload, headers=headers, timeout=self.timeout)
            if resp.status_code in (200, 202):
                res_data = resp.json()
                logger.info("Successfully proposed remediation to Gate: action_id=%s, state=%s",
                            res_data.get("id"), res_data.get("state"))
                return res_data
            else:
                logger.error("Remediation Gate rejected proposal: %d %s", resp.status_code, resp.text)
                return {"status": "ERROR", "code": resp.status_code, "error": resp.text}
        except Exception as e:
            logger.error("Failed connecting to Remediation Gate: %s", e)
            return {"status": "ERROR", "error": str(e)}
