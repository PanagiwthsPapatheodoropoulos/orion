import json
import logging
import os
import time

import requests

from app import aws_clients
from app.incident_notifier import IncidentNotifier
from app.incident_store import IncidentStore
from app.lakehouse_writer import LakehouseWriter
from app.metrics import INCIDENTS_PROCESSED, RCA_EXECUTION_DURATION, SQS_PROCESSING_ERRORS
from app.rca_engine import RcaEngine
from app.remediation_gate_client import RemediationGateClient

logger = logging.getLogger("orion.sqs_consumer")


class SqsConsumer:
    def __init__(self, rca_engine: RcaEngine, incident_store: IncidentStore,
                 lakehouse_writer: LakehouseWriter, notifier: IncidentNotifier,
                 remediation_gate_client: RemediationGateClient):
        self.rca_engine = rca_engine
        self.topology = rca_engine.topology_client
        self.incident_store = incident_store
        self.lakehouse_writer = lakehouse_writer
        self.notifier = notifier
        self.remediation_gate_client = remediation_gate_client

        self.sqs = aws_clients.client("sqs")
        self.queue_name = os.getenv("SQS_QUEUE_NAME", "incident-analysis-queue")
        self.max_messages = int(os.getenv("SQS_MAX_MESSAGES", "5"))
        self.wait_seconds = int(os.getenv("SQS_WAIT_SECONDS", "10"))
        self.dedup_ttl = int(os.getenv("INCIDENT_DEDUP_TTL_SECONDS", "300"))
        self.auto_enabled = os.getenv("AUTO_REMEDIATION_ENABLED", "false").lower() == "true"
        self.auto_min_conf = float(os.getenv("AUTO_REMEDIATION_MIN_CONFIDENCE", "0.8"))
        self.auto_cooldown = int(os.getenv("AUTO_REMEDIATION_COOLDOWN_SECONDS", "900"))
        self._auto_cached = self.auto_enabled          # env value is only the fallback
        self._auto_checked_at = 0.0
        self._policy_cached: dict = {}
        self.queue_url = self._get_queue_url()
        self.running = False

    def _get_queue_url(self) -> str:
        attempts = int(os.getenv("SQS_STARTUP_ATTEMPTS", "30"))
        for _ in range(attempts):
            try:
                return self.sqs.get_queue_url(QueueName=self.queue_name)["QueueUrl"]
            except Exception:
                time.sleep(2)
        raise RuntimeError(f"Queue {self.queue_name} not found.")

    def start(self):
        self.running = True
        logger.info("Starting SQS consumer on %s (auto-remediation=%s)", self.queue_url, self.auto_enabled)
        while self.running:
            try:
                response = self.sqs.receive_message(
                    QueueUrl=self.queue_url, MaxNumberOfMessages=self.max_messages, WaitTimeSeconds=self.wait_seconds)
                for msg in response.get("Messages", []):
                    self._handle_message(msg)
            except Exception as e:
                SQS_PROCESSING_ERRORS.inc()
                logger.error("Error in SQS receive loop: %s", e)
                time.sleep(2)

    def stop(self):
        self.running = False

    def _delete(self, msg: dict):
        self.sqs.delete_message(QueueUrl=self.queue_url, ReceiptHandle=msg["ReceiptHandle"])

    def _handle_message(self, msg: dict):
        lock_key = None
        try:
            body = json.loads(msg["Body"])
            payload = json.loads(body["Message"]) if "Message" in body else body
            service_name = payload.get("serviceName")
            if not service_name:
                logger.warning("Dropping message without serviceName")
                self._delete(msg)
                return

            with RCA_EXECUTION_DURATION.time():
                verdict = self.rca_engine.analyze(service_name, self._live_policy())

            lock_key = f"orion:incident-lock:{verdict['root_cause_service']}"
            if not self.topology.try_lock(lock_key, self.dedup_ttl):
                INCIDENTS_PROCESSED.labels(status="deduplicated").inc()
                lock_key = None                      # lock belongs to another incident; do not release it
                self._delete(msg)
                return

            self.incident_store.save_incident(verdict)
            self.lakehouse_writer.archive_incident(verdict)
            self.notifier.notify(verdict)
            self._maybe_auto_remediate(verdict)

            INCIDENTS_PROCESSED.labels(status="success").inc()
            self._delete(msg)
        except Exception as e:
            SQS_PROCESSING_ERRORS.inc()
            logger.error("Failed processing message: %s", e)
            if lock_key:
                self.topology.unlock(lock_key)       # avoid dedup-dropping the SQS retry
            # leave message in queue for redelivery -> DLQ after maxReceiveCount

    def _live_policy(self) -> dict:
        """The Gate owns the policy (editable in the UI). Cached for 10 s; an empty dict means 'use the env fallbacks'."""
        now = time.time()
        if now - self._auto_checked_at > 10:
            self._auto_checked_at = now
            try:
                gate = self.remediation_gate_client
                r = requests.get(f"{gate.gate_url}/api/remediation/internal/policy",
                                 headers={"X-Orion-Internal-Secret": gate.shared_secret}, timeout=3)
                if r.status_code == 200:
                    self._policy_cached = r.json()
                    self._auto_cached = bool(self._policy_cached.get("enabled"))
            except Exception as e:
                logger.debug("Could not read the live policy, keeping %s: %s", self._auto_cached, e)
        return self._policy_cached

    def _auto_enabled(self) -> bool:
        self._live_policy()
        return self._auto_cached

    def _maybe_auto_remediate(self, verdict: dict):
        action = verdict["recommended_action"]
        if not self._auto_enabled() or action["action"] == "NO_ACTION":
            return
        if verdict["confidence"] < self.auto_min_conf:
            logger.info("Auto-remediation skipped: confidence %.2f < %.2f", verdict["confidence"], self.auto_min_conf)
            return
        if not self.topology.try_lock(f"orion:remediation-lock:{action['target']}", self.auto_cooldown):
            logger.info("Auto-remediation skipped: cooldown active for %s", action["target"])
            return
        # Propose to Java Remediation Gate (Policy-as-Code will auto-approve or queue for human review)
        res = self.remediation_gate_client.propose_remediation(verdict)
        if res.get("status") == "ERROR":
            # nothing was proposed: do not keep the cooldown, or the next incident is silently suppressed for 15 minutes
            self.topology.unlock(f"orion:remediation-lock:{action['target']}")
