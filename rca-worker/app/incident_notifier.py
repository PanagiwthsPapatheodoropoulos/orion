import os
import json
import logging
import requests

logger = logging.getLogger("orion.incident_notifier")

class IncidentNotifier:
    def __init__(self):
        self.ingestion_base = os.getenv("INGESTION_CORE_BASE", "http://ingestion-core:8080")
        self.shared_secret = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
        if not self.shared_secret:
            raise RuntimeError("ORION_INTERNAL_SHARED_SECRET is required")
        self.timeout = float(os.getenv("NOTIFY_TIMEOUT_SECONDS", "3"))
        self.session = requests.Session()
        self.session.headers.update({
            "Content-Type": "application/json",
            "X-Orion-Internal-Secret": self.shared_secret
        })

    def notify(self, incident: dict):
        url = f"{self.ingestion_base}/api/internal/incidents/notify"
        try:
            res = self.session.post(url, data=json.dumps(incident), timeout=self.timeout)
            if res.status_code == 200:
                logger.info("Successfully notified Ingestion Core of incident %s", incident["incident_id"])
            else:
                logger.warning("Failed to notify Ingestion Core: HTTP %s", res.status_code)
        except Exception as e:
            # το live push είναι best-effort: το incident υπάρχει ήδη στο DynamoDB και φορτώνεται από το UI
            logger.error("Error calling Ingestion Core webhook: %s", e)
