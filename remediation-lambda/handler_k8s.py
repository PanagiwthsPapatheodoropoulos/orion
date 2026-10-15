"""
Production remediation χωρίς privileged docker.sock.

- Τρέχει ως Deployment (helm: remediation-handler.yaml) με δικό του ServiceAccount.
- RBAC: ClusterRole (get/list/delete pods) + RoleBinding ΜΟΝΟ στα namespaces που εμφανίζονται στο registry (ΟΧΙ ClusterRoleBinding).
- Registry targets (service -> namespace + label selector) από ConfigMap: ΜΟΝΗ πηγή αλήθειας, δεν υποθέτουμε labels.
- "Restart" = pod delete· το ReplicaSet το αναδημιουργεί.
- Σε πραγματικό AWS: IRSA role με sqs:ReceiveMessage/DeleteMessage/GetQueueUrl στο remediation queue.
"""
import hashlib
import hmac
import json
import logging
import os
import signal
import time

import boto3
import requests
from kubernetes import client, config

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("orion.k8s_remediation")

POLL_QUEUE_NAME = os.getenv("REMEDIATION_QUEUE_NAME", "remediation-actions-queue")
TARGETS_CONFIG_PATH = os.getenv("REMEDIATION_TARGETS_CONFIG", "/etc/orion/remediation-targets.json")
# Πόσα pods διαγράφονται ανά ενέργεια (default 1: αποφεύγει να πέσουν όλα τα replicas ταυτόχρονα)
MAX_PODS_PER_ACTION = int(os.getenv("REMEDIATION_MAX_PODS_PER_ACTION", "1"))
GRACE_SECONDS = int(os.getenv("REMEDIATION_POD_GRACE_SECONDS", "10"))

SIGNING_KEY = os.getenv("ORION_REMEDIATION_SIGNING_KEY", "")
GATE_URL = os.getenv("REMEDIATION_GATE_URL", "http://orion-ingestion-core:8080").rstrip("/")
INTERNAL_SECRET = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")

_running = True


def _stop(*_):
    global _running
    _running = False


def _load_target_registry() -> dict:
    try:
        with open(TARGETS_CONFIG_PATH, "r") as f:
            return json.load(f)
    except FileNotFoundError:
        logger.warning("No remediation-targets config at %s — no targets are allowlisted.", TARGETS_CONFIG_PATH)
        return {}
    except json.JSONDecodeError as e:
        logger.error("Invalid JSON in %s: %s — treating as empty allowlist.", TARGETS_CONFIG_PATH, e)
        return {}


def _load_k8s_client() -> client.CoreV1Api:
    try:
        config.load_incluster_config()
    except config.ConfigException:
        config.load_kube_config()  # local testing
    return client.CoreV1Api()


def _sqs_client():
    kw = {"region_name": os.getenv("AWS_REGION", "us-east-1")}
    endpoint = os.getenv("AWS_ENDPOINT_OVERRIDE")
    if endpoint:
        kw["endpoint_url"] = endpoint
    return boto3.client("sqs", **kw)


def verify_signature(msg: dict) -> bool:
    sig, params_json = msg.get("signature"), msg.get("parameters_json")
    if not SIGNING_KEY or not sig or not isinstance(params_json, str):
        return False
    canonical = "|".join([str(msg.get("action_id")), str(msg.get("incident_id")), str(msg.get("service_name")),
                          str(msg.get("action_type")), str(msg.get("issued_at")), str(msg.get("expires_at")),
                          hashlib.sha256(params_json.encode("utf-8")).hexdigest()])
    expected = hmac.new(SIGNING_KEY.encode("utf-8"), canonical.encode("utf-8"), hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, sig)


def report_result(action_id: str, status: str, result: dict):
    if not action_id:
        return
    try:
        requests.post(f"{GATE_URL}/api/remediation/internal/{action_id}/result",
                      json={"status": status, "result": result},
                      headers={"X-Orion-Internal-Secret": INTERNAL_SECRET}, timeout=5)
    except Exception as e:
        logger.warning("Could not report result for %s: %s", action_id, e)


def restart_via_pod_delete(k8s: client.CoreV1Api, target_service: str, target_registry: dict) -> dict:
    entry = target_registry.get(target_service)
    if entry is None:
        logger.warning("target_service=%s not in registry — refusing.", target_service)
        return {"status": "REJECTED", "reason": "target_not_in_registry", "target": target_service}

    namespace, selector = entry["namespace"], entry["label_selector"]
    pods = k8s.list_namespaced_pod(namespace=namespace, label_selector=selector)
    if not pods.items:
        logger.warning("No pods for %s (namespace=%s, selector=%s)", target_service, namespace, selector)
        return {"status": "NO_MATCHING_PODS", "target": target_service}

    # Πρώτα τα pods που δεν είναι Ready (πιθανότερα προβληματικά), μετά τα υπόλοιπα
    def ready(p):
        return any(c.type == "Ready" and c.status == "True" for c in (p.status.conditions or []))
    candidates = sorted(pods.items, key=ready)[:MAX_PODS_PER_ACTION]

    restarted = []
    for pod in candidates:
        logger.info("Deleting pod %s (namespace=%s) to trigger recreation", pod.metadata.name, namespace)
        k8s.delete_namespaced_pod(name=pod.metadata.name, namespace=namespace, grace_period_seconds=GRACE_SECONDS)
        restarted.append(pod.metadata.name)

    return {"status": "SUCCESS", "restarted_pods": restarted, "target": target_service, "namespace": namespace}


def handle_verdict(k8s: client.CoreV1Api, msg: dict, target_registry: dict) -> dict:
    action_id = msg.get("action_id")
    if not verify_signature(msg):
        logger.error("Invalid signature for action %s: ignoring", action_id)
        return {"status": "REJECTED", "reason": "invalid_signature"}
    if time.time() > float(msg.get("expires_at") or 0):
        res = {"status": "FAILED", "reason": "action_expired"}
        report_result(action_id, "FAILED", res)
        return res
    action_type, target = msg.get("action_type"), msg.get("service_name")
    if action_type == "RESTART_CONTAINER":
        res = restart_via_pod_delete(k8s, target, target_registry)
        report_result(action_id, "SUCCESS" if res.get("status") == "SUCCESS" else "FAILED", res)
        return res
    res = {"status": "NO_ACTION", "reason": f"{action_type} has no Kubernetes executor"}
    report_result(action_id, "FAILED", res)
    return res


def _wait_for_queue(sqs) -> str:
    """The queue is created by the bootstrap job; wait for it instead of crashing."""
    while _running:
        try:
            return sqs.get_queue_url(QueueName=POLL_QUEUE_NAME)["QueueUrl"]
        except Exception as e:
            logger.warning("Queue %s is not available yet (%s), retrying in 5s", POLL_QUEUE_NAME, e)
            time.sleep(5)
    raise SystemExit(0)


def main_loop():
    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    k8s = _load_k8s_client()
    sqs = _sqs_client()
    queue_url = _wait_for_queue(sqs)
    logger.info("K8s remediation handler started. Queue=%s Targets=%s", queue_url, list(_load_target_registry().keys()))
    while _running:
        try:
            response = sqs.receive_message(QueueUrl=queue_url, MaxNumberOfMessages=5, WaitTimeSeconds=10)
            for msg in response.get("Messages", []):
                body = json.loads(msg["Body"])
                verdict = json.loads(body["Message"]) if "Message" in body else body
                result = handle_verdict(k8s, verdict, _load_target_registry())   # re-read: ConfigMap updates apply live
                logger.info("Remediation result: %s", result)
                sqs.delete_message(QueueUrl=queue_url, ReceiptHandle=msg["ReceiptHandle"])
        except Exception as e:
            logger.error("Error in remediation poll loop: %s", e)
            time.sleep(2)


if __name__ == "__main__":
    main_loop()
