"""Kubernetes infra watcher (read-only): reports OOMKilled, crash loops and unhealthy pods as INFRA findings."""
import logging
import os
import time

import requests

from app import k8s_common
from app.infra_detector import drop_seen, error_blocks, log_severity, mask, sane_cursor

logger = logging.getLogger("orion.infra_detector_k8s")

TYPES = {"OOM_KILLED": "OOM_KILLED", "CRASH_LOOP": "CRASH_LOOP", "UNHEALTHY": "UNHEALTHY_CONTAINER"}


class K8sInfraDetector:
    def __init__(self):
        self.ingest_url = os.getenv("INGESTION_CORE_BASE", "http://ingestion-core:8080").rstrip("/") + "/api/internal/findings/infra"
        self.secret = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
        self.interval = int(os.getenv("INFRA_SCAN_INTERVAL_SECONDS", "30"))
        self.timeout = float(os.getenv("INFRA_HTTP_TIMEOUT_SECONDS", "5"))
        self.session = requests.Session()
        self.log_scan = (os.getenv("INFRA_LOG_SCAN") or "true").lower() == "true"
        self._since: dict = {}
        self._seen: dict = {}   # newest log line already processed per pod/container, in ns
        if not self.secret:
            logger.error("ORION_INTERNAL_SHARED_SECRET is empty: findings will be rejected by ingestion-core")

    def scan_once(self):
        for service in k8s_common.load_registry():
            try:
                d = k8s_common.inspect_service(service)
                ftype = TYPES.get(d["diagnosis"])
                if ftype:
                    self._report(service, ftype, d)
                if self.log_scan:
                    self._scan_logs(service)
            except Exception as e:
                logger.warning("Scan failed for %s: %s", service, e)

    def _scan_logs(self, service: str):
        """Errors in the logs of RUNNING pods (JSON or plain text). Only new lines are read on every scan."""
        entry = k8s_common.load_registry().get(service)
        if not entry:
            return
        now = time.time()
        self._since = {k: v for k, v in self._since.items() if now - v < 3600}   # forget pods that are gone
        self._seen = {k: v for k, v in self._seen.items() if k in self._since}
        try:
            pods = k8s_common.core_api().list_namespaced_pod(namespace=entry["namespace"],
                                                             label_selector=entry["label_selector"]).items
        except Exception as e:
            logger.warning("Could not list pods for %s: %s", service, e)
            return
        for pod in pods:
            if (pod.status.phase or "") not in ("Running", "Failed"):
                continue
            for cs in pod.status.container_statuses or []:
                running = bool(cs.state and cs.state.running)
                crashed_before = bool((cs.restart_count or 0) > 0 and cs.last_state and cs.last_state.terminated)
                if not running and not crashed_before:
                    continue   # waiting with no history: nothing to read
                key = f"{entry['namespace']}/{pod.metadata.name}/{cs.name}"
                last = self._since.get(key)
                secs = 300 if last is None else max(5, min(int(now - last) + 2, 3600))
                self._since[key] = now
                try:
                    text = k8s_common.core_api().read_namespaced_pod_log(
                        pod.metadata.name, entry["namespace"], container=cs.name, since_seconds=secs, tail_lines=500,
                        timestamps=True, previous=not running)   # a crash-looping container is "waiting": its evidence is in the previous run
                except Exception:
                    continue
                text, newest = drop_seen(text or "", sane_cursor(self._seen.get(key), now))
                if newest:
                    self._seen[key] = newest
                for blk in error_blocks(text):
                    head = mask(blk["head"], 200)
                    self._post({
                        "type": "LOG_ERROR", "severity": log_severity(blk), "service": service,
                        "resource": f"{entry['namespace']}/{cs.name}::{blk['sig'][:160]}",   # stable across pod re-creations
                        "title": f"{service}: {head[:140]}",
                        "summary": f"Pod '{pod.metadata.name}' container '{cs.name}' logged {blk['count']} error(s) since the last scan. First line: {head}",
                        "evidence": {"platform": "kubernetes", "namespace": entry["namespace"], "pod": pod.metadata.name,
                                     "containerName": cs.name, "logTail": mask(blk["text"], 1500),
                                     "logStack": mask(blk["text"], 6000), "errorCount": blk["count"],
                                     "exceptionType": blk["exc"]},
                    }, service)

    def _post(self, payload: dict, service: str):
        try:
            r = self.session.post(self.ingest_url, json=payload, timeout=self.timeout,
                                  headers={"X-Orion-Internal-Secret": self.secret})
            if r.status_code >= 300:
                logger.warning("ingestion-core rejected %s for %s: %s %s", payload["type"], service, r.status_code, r.text[:200])
        except Exception as e:
            logger.warning("Could not report %s for %s: %s", payload["type"], service, e)

    def _report(self, service: str, ftype: str, d: dict):
        pod, reason = d.get("pod"), d.get("reason")
        restarts = d.get("restart_count", 0)
        title = {"OOM_KILLED": f"{service} was OOMKilled",
                 "CRASH_LOOP": f"{service} is crash-looping ({reason})",
                 "UNHEALTHY_CONTAINER": f"{service} is unhealthy ({reason})"}[ftype]
        severity = "CRITICAL" if ftype == "OOM_KILLED" or restarts >= 2 * k8s_common.RESTART_THRESHOLD else "HIGH"
        payload = {
            "type": ftype, "severity": severity, "service": service,
            "resource": f"{d.get('namespace')}/{d.get('container')}",   # stable across pod re-creations
            "title": title,
            "summary": f"Pod '{pod}' container '{d.get('container')}': {reason}, restarts={restarts}, exit code {d.get('exit_code')}.",
            "evidence": {"platform": "kubernetes", "namespace": d.get("namespace"), "pod": pod,
                         "containerName": d.get("container"), "reason": reason, "exitCode": d.get("exit_code"),
                         "restartCount": restarts, "memLimitMb": d.get("current_memory_limit_mb"),
                         "logTail": mask(d.get("log_tail") or "")},
        }
        try:
            r = self.session.post(self.ingest_url, json=payload, timeout=self.timeout,
                                  headers={"X-Orion-Internal-Secret": self.secret})
            if r.status_code >= 300:
                logger.warning("ingestion-core rejected %s for %s: %s %s", ftype, service, r.status_code, r.text[:200])
        except Exception as e:
            logger.warning("Could not report %s for %s: %s", ftype, service, e)

    def run_forever(self):
        logger.info("K8s infra detector started (interval=%ss)", self.interval)
        while True:
            try:
                self.scan_once()
            except Exception as e:
                logger.warning("Scan loop error: %s", e)
            time.sleep(self.interval)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
    K8sInfraDetector().run_forever()
