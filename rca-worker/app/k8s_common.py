"""Read-only Kubernetes helpers shared by the RCA diagnostics and the infra watcher."""
import json
import logging
import os
from datetime import datetime, timezone

logger = logging.getLogger("orion.k8s")

TARGETS_PATH = os.getenv("REMEDIATION_TARGETS_CONFIG", "/etc/orion/remediation-targets.json")
RESTART_THRESHOLD = int(os.getenv("INFRA_RESTART_THRESHOLD", "3"))
RECENT_SECONDS = int(os.getenv("INFRA_RECENT_SECONDS", "900"))
NOT_READY_SECONDS = int(os.getenv("INFRA_NOT_READY_SECONDS", "180"))
BAD_WAITING = {"ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "CreateContainerError", "InvalidImageName"}
_api = None


def load_registry() -> dict:
    """service -> {namespace, label_selector}. Re-read on every call so ConfigMap updates apply without a restart."""
    try:
        with open(TARGETS_PATH, "r") as f:
            return json.load(f)
    except (FileNotFoundError, json.JSONDecodeError) as e:
        logger.warning("No usable target registry at %s: %s", TARGETS_PATH, e)
        return {}


def core_api():
    global _api
    if _api is None:
        from kubernetes import client, config
        try:
            config.load_incluster_config()
        except config.ConfigException:
            config.load_kube_config()
        _api = client.CoreV1Api()
    return _api


def parse_mem_mb(q) -> int:
    """Kubernetes quantity -> MiB."""
    if not q:
        return 0
    q = str(q)
    units = {"Ki": 1 / 1024, "Mi": 1, "Gi": 1024, "Ti": 1024 * 1024,
             "K": 1000 / 1048576, "M": 1e6 / 1048576, "G": 1e9 / 1048576, "T": 1e12 / 1048576}
    try:
        for suffix, factor in units.items():
            if q.endswith(suffix):
                return int(float(q[: -len(suffix)]) * factor)
        return int(float(q) / 1048576)
    except ValueError:
        return 0


def _age(ts) -> float:
    return (datetime.now(timezone.utc) - ts).total_seconds() if ts else float("inf")


def _mem_limit_mb(pod, container_name: str) -> int:
    """MiB limit of one container (regular or init). 0 means NO memory limit is set, never 'unknown'."""
    for c in list(pod.spec.containers or []) + list(pod.spec.init_containers or []):
        if c.name == container_name:
            limits = (c.resources.limits if c.resources else None) or {}
            return parse_mem_mb(limits.get("memory"))
    return 0


def _verdict(cs):
    """(rank, diagnosis, reason) for one container status; a higher rank is worse."""
    state, last = cs.state, cs.last_state
    waiting = state.waiting.reason if state and state.waiting else None
    term = state.terminated if state and state.terminated else None
    last_term = last.terminated if last and last.terminated else None
    for t in (term, last_term):
        if t and t.reason == "OOMKilled" and _age(t.finished_at) < RECENT_SECONDS:
            return 3, "OOM_KILLED", "OOMKilled"
    if waiting == "CrashLoopBackOff":
        return 2, "CRASH_LOOP", waiting
    if (last_term and last_term.exit_code not in (0, None) and cs.restart_count >= RESTART_THRESHOLD
            and _age(last_term.finished_at) < RECENT_SECONDS):
        return 2, "CRASH_LOOP", f"exit {last_term.exit_code}"
    if waiting in BAD_WAITING:
        return 1, "UNHEALTHY", waiting
    if not cs.ready and state and state.running and _age(state.running.started_at) > NOT_READY_SECONDS:
        return 1, "UNHEALTHY", "NotReady"
    return 0, "NORMAL", ""


def log_tail(pod_name: str, namespace: str, container: str, previous: bool) -> str:
    try:
        return core_api().read_namespaced_pod_log(pod_name, namespace, container=container,
                                                  previous=previous, tail_lines=40)
    except Exception:
        return ""


def inspect_service(service: str) -> dict:
    """Same shape as DiagnosticAgent.inspect_service_container, computed from the pods of a registry target."""
    result = {"service_name": service, "platform": "kubernetes", "container_id": service, "status": "unknown",
              "oom_killed": False, "exit_code": 0, "restart_count": 0, "current_memory_limit_mb": 0,
              "crash_log_snippet": None, "diagnosis": "NORMAL"}
    entry = load_registry().get(service)
    if not entry:
        return result
    try:
        pods = core_api().list_namespaced_pod(namespace=entry["namespace"],
                                              label_selector=entry["label_selector"]).items
    except Exception as e:
        logger.warning("Could not list pods for %s: %s", service, e)
        return result

    worst = (0, "NORMAL", "", None, None)
    for pod in pods:
        # init containers crash-loop too (a failing migration keeps the whole pod in Init:CrashLoopBackOff)
        for cs in list(pod.status.container_statuses or []) + list(pod.status.init_container_statuses or []):
            rank, diagnosis, reason = _verdict(cs)
            if rank > worst[0]:
                worst = (rank, diagnosis, reason, pod, cs)
    rank, diagnosis, reason, pod, cs = worst
    if pods:
        result["status"] = "running"
    if pod is None:
        return result

    last = cs.last_state.terminated if cs.last_state and cs.last_state.terminated else None
    logs = log_tail(pod.metadata.name, entry["namespace"], cs.name, True) \
        or log_tail(pod.metadata.name, entry["namespace"], cs.name, False)
    result.update(diagnosis=diagnosis, oom_killed=diagnosis == "OOM_KILLED",
                  status="restarting" if diagnosis == "CRASH_LOOP" else "running",
                  exit_code=int(last.exit_code) if last and last.exit_code is not None else 0,
                  restart_count=int(cs.restart_count or 0),
                  current_memory_limit_mb=_mem_limit_mb(pod, cs.name),
                  pod=pod.metadata.name, container=cs.name, namespace=entry["namespace"], reason=reason,
                  crash_log_snippet=logs[-500:] if logs else None, log_tail=logs)
    return result
