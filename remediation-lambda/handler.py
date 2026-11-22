import hashlib
import hmac
import json
import logging
import os
import re
import time

import docker
import requests

logger = logging.getLogger()
logger.setLevel(logging.INFO)

ALLOWED_TARGETS = {t.strip() for t in re.split(r"[;,]", os.getenv("ALLOWED_TARGETS", "")) if t.strip()}
# explicit opt-in set only by the dev bootstrap: an empty allowlist otherwise permits NOTHING (fail closed)
ALLOW_ALL_TARGETS = os.getenv("ALLOW_ALL_TARGETS", "false").strip().lower() == "true"


def target_allowed(target) -> bool:
    if not target:
        return False
    if ALLOWED_TARGETS:
        return target in ALLOWED_TARGETS
    return ALLOW_ALL_TARGETS
PROTECTED_PROJECTS = {p.strip() for p in os.getenv("PROTECTED_COMPOSE_PROJECTS", "orion").split(",") if p.strip()}
SIGNING_KEY = os.getenv("ORION_REMEDIATION_SIGNING_KEY") or os.getenv("ORION_JWT_SECRET") or ""   # no default: fail closed
GATE_URL = os.getenv("REMEDIATION_GATE_URL", "http://ingestion-core:8080").rstrip("/")
INTERNAL_SECRET = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
MAX_MEMORY_MB = int(os.getenv("ORION_MAX_MEMORY_LIMIT_MB", "4096"))


def find_containers(client, target: str, params: dict | None = None) -> list:
    """Exact match by compose service label first, then by exact container name. Never substring.
    compose_project / container_id in the (signed) parameters pin the action to ONE container, so two
    projects that both have a service called "backend" are never touched together."""
    params = params or {}
    found = client.containers.list(all=True, filters={"label": f"com.docker.compose.service={target}"})
    if not found:
        found = [c for c in client.containers.list(all=True, filters={"name": target}) if c.name.lstrip("/") == target]
    found = [c for c in found if c.labels.get("com.docker.compose.project") not in PROTECTED_PROJECTS]
    project = str(params.get("compose_project") or "")
    if project:
        found = [c for c in found if c.labels.get("com.docker.compose.project") == project]
    cid = str(params.get("container_id") or "")
    if len(cid) >= 12 and cid != target:
        narrowed = [c for c in found if c.id.startswith(cid)]
        if narrowed:
            found = narrowed
    return found


def canonical(msg: dict, params_json: str) -> str:
    return "|".join([
        str(msg.get("action_id")), str(msg.get("incident_id")), str(msg.get("service_name")),
        str(msg.get("action_type")), str(msg.get("issued_at")), str(msg.get("expires_at")),
        hashlib.sha256(params_json.encode("utf-8")).hexdigest(),
    ])


def verify_signature(msg: dict, key: str) -> bool:
    sig, params_json = msg.get("signature"), msg.get("parameters_json")
    if not key or not sig or not isinstance(params_json, str):
        return False
    expected = hmac.new(key.encode("utf-8"), canonical(msg, params_json).encode("utf-8"), hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, sig)


def report_result_to_gate(action_id: str, status: str, result_data: dict):
    if not action_id:
        return
    url = f"{GATE_URL}/api/remediation/internal/{action_id}/result"
    for attempt in range(3):
        try:
            r = requests.post(url, json={"status": status, "result": result_data},
                              headers={"Content-Type": "application/json", "X-Orion-Internal-Secret": INTERNAL_SECRET},
                              timeout=5.0)
            if r.status_code < 300 or r.status_code in (403, 409):   # 409 = already closed, 403 = wrong secret: retrying is pointless
                logger.info("Reported result for action %s (HTTP %s)", action_id, r.status_code)
                return
            logger.warning("Gate answered HTTP %s for action %s", r.status_code, action_id)
        except Exception as e:
            logger.warning("Failed reporting result to Remediation Gate: %s", e)
        time.sleep(1 + attempt)


def _fail(action_id, target, reason, status="FAILED") -> dict:
    res = {"status": status, "reason": reason, "target": target}
    report_result_to_gate(action_id, "FAILED", res)
    return res


def _handle(get_client, msg: dict) -> dict:
    action_id, action_type, target = msg.get("action_id"), msg.get("action_type"), msg.get("service_name")

    # 1. Authenticity. Never report on an unauthenticated message: its action_id cannot be trusted.
    if not verify_signature(msg, SIGNING_KEY):
        logger.error("HMAC verification failed for action %s (is ORION_REMEDIATION_SIGNING_KEY set on this function?)", action_id)
        return {"status": "REJECTED", "reason": "invalid_signature"}
    if time.time() > float(msg.get("expires_at") or 0):
        return _fail(action_id, target, "action_expired")
    if not target_allowed(target):
        return _fail(action_id, target, "target_not_allowlisted", "REJECTED")

    params = json.loads(msg["parameters_json"])   # the exact string covered by the signature
    try:
        client = get_client()
    except Exception as e:
        return _fail(action_id, target, f"docker_unreachable: {e}")

    containers = find_containers(client, target, params)
    if not containers:
        return _fail(action_id, target, "no_matching_container")
    logger.info("Executing %s on %s (action_id=%s)", action_type, target, action_id)

    if action_type == "RESTART_CONTAINER":
        restarted = []
        for c in containers:
            c.restart(timeout=10)
            c.reload()
            restarted.append({"name": c.name, "status_after": c.status})
        ok = all(r["status_after"] == "running" for r in restarted)
        res = {"status": "SUCCESS" if ok else "FAILED", "action": action_type, "restarted_containers": restarted}
        report_result_to_gate(action_id, res["status"], res)
        return res

    if action_type == "INCREASE_MEMORY_LIMIT":
        new_limit = int(params.get("new_limit_mb") or 0)
        if new_limit <= 0 or new_limit > MAX_MEMORY_MB:   # defence in depth: the executor enforces its own ceiling
            return _fail(action_id, target, f"memory_limit_out_of_bounds ({new_limit}MB)")
        updated = []
        for c in containers:
            c.update(mem_limit=f"{new_limit}m", memswap_limit=f"{new_limit * 2}m")
            c.reload()
            if c.status in ("exited", "created"):   # OOM-killed without a restart policy: bring it back with the new limit
                c.start()
            updated.append(c.name)
        res = {"status": "SUCCESS", "action": action_type, "updated_containers": updated, "new_limit_mb": new_limit}
        report_result_to_gate(action_id, "SUCCESS", res)
        return res

    return _fail(action_id, target, f"unsupported_action:{action_type}")


def lambda_handler(event, context):
    """SECURITY: talks to the Docker daemon through the mounted socket. Local dev only; use handler_k8s.py on Kubernetes."""
    client_holder = {}

    def get_client():
        if "c" not in client_holder:
            client_holder["c"] = docker.from_env()
        return client_holder["c"]

    results = []
    for record in event.get("Records", []):
        msg = json.loads(record.get("Sns", {}).get("Message", "{}"))
        try:
            results.append(_handle(get_client, msg))
        except Exception as e:
            logger.exception("Remediation executor crashed")
            if isinstance(msg, dict) and verify_signature(msg, SIGNING_KEY):   # never report on an unauthenticated message
                results.append(_fail(msg.get("action_id"), msg.get("service_name"), f"executor_error: {e}"))
            else:
                results.append({"status": "REJECTED", "reason": "executor_error"})
    return {"results": results} if results else {"status": "NO_ACTION"}
