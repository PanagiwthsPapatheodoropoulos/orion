import os
import json
import logging
import random
import time
import requests

logger = logging.getLogger("orion.incident_notifier")

class IncidentNotifier:
    def __init__(self):
        self.ingestion_base = os.getenv("INGESTION_CORE_BASE", "http://ingestion-core:8080")
        self.shared_secret = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
        if not self.shared_secret:
            raise RuntimeError("ORION_INTERNAL_SHARED_SECRET is required")
        self.timeout = float(os.getenv("NOTIFY_TIMEOUT_SECONDS", "3"))
        self.retries = max(1, int(os.getenv("NOTIFY_RETRIES", "3")))
        self.backoff = float(os.getenv("NOTIFY_BACKOFF_SECONDS", "0.5"))
        if self.ingestion_base.startswith("http://") and os.getenv("ORION_RUNTIME", "docker").lower() == "kubernetes":
            logger.warning("INGESTION_CORE_BASE is plain http inside the cluster: the shared secret travels unencrypted. "
                           "Use a service mesh with mTLS, or terminate TLS in ingestion-core and set REQUESTS_CA_BUNDLE.")
        self.session = requests.Session()
        self.session.headers.update({
            "Content-Type": "application/json",
            "X-Orion-Internal-Secret": self.shared_secret
        })

    def notify(self, incident: dict):
        url = f"{self.ingestion_base}/api/internal/incidents/notify"
        payload = json.dumps(incident)
        last_error = None
        for attempt in range(self.retries):
            try:
                res = self.session.post(url, data=payload, timeout=self.timeout)
                if res.status_code == 200:
                    logger.info("Successfully notified Ingestion Core of incident %s", incident["incident_id"])
                    return
                if res.status_code < 500 and res.status_code != 429:
                    logger.warning("Ingestion Core refused the incident notification: HTTP %s (not retried)", res.status_code)
                    return
                last_error = f"HTTP {res.status_code}"
            except Exception as e:
                last_error = e
            logger.warning("Incident notification attempt %d/%d failed: %s", attempt + 1, self.retries, last_error)
            if attempt + 1 < self.retries:
                time.sleep(min(self.backoff * 2 ** attempt, 5.0) + random.uniform(0, 0.25))
        # the live push is best-effort: the incident already exists in DynamoDB and is loaded by the UI from there
        logger.error("Error calling Ingestion Core webhook after %d attempts: %s", self.retries, last_error)
