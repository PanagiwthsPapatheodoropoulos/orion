"""
Diagnostic Agent: Interacts with the read-only Docker proxy to collect
container health metrics, exit codes, OOMKilled status, and recent crash logs.
"""
import logging
import os
import requests

logger = logging.getLogger("orion.diagnostic_agent")
PROTECTED_PROJECTS = {p.strip() for p in os.getenv("ORION_PROTECTED_COMPOSE_PROJECTS", "orion").split(",") if p.strip()}


class DiagnosticAgent:
    def __init__(self, proxy_url: str = None):
        self.proxy_url = (proxy_url or os.getenv("DOCKER_PROXY_URL", "http://docker-proxy:2375")).rstrip("/")
        self.timeout = float(os.getenv("DOCKER_PROXY_TIMEOUT_SECONDS", "3.0"))

    def inspect_service_container(self, service_name: str) -> dict:
        """
        Inspects containers matching the service name via read-only docker-proxy.
        Returns a dictionary with container state, exit code, oom_killed flag, and crash stack traces.
        """
        if os.getenv("ORION_RUNTIME", "docker").lower() == "kubernetes":
            from app.k8s_common import inspect_service
            return inspect_service(service_name)

        result = {
            "service_name": service_name,
            "container_id": None,
            "status": "unknown",
            "oom_killed": False,
            "exit_code": 0,
            "restart_count": 0,
            "current_memory_limit_mb": 0,
            "crash_log_snippet": None,
            "diagnosis": "NORMAL",
        }

        try:
            # 1. Find container by name
            url = f"{self.proxy_url}/containers/json?all=1"
            resp = requests.get(url, timeout=self.timeout)
            if resp.status_code != 200:
                logger.warning("Failed to query docker-proxy containers: %d", resp.status_code)
                return result

            containers = resp.json()
            target_container = None
            for c in containers:
                if (c.get("Labels") or {}).get("com.docker.compose.project") in PROTECTED_PROJECTS:
                    continue   # never diagnose ORION's own stack, even when a user service shares a name
                names = [n.lstrip("/") for n in c.get("Names", [])]
                svc_label = (c.get("Labels") or {}).get("com.docker.compose.service")
                if svc_label == service_name or service_name in names:
                    target_container = c
                    break

            if not target_container:
                logger.info("No container found matching service '%s'", service_name)
                return result

            cid = target_container["Id"]
            result["container_id"] = cid[:12]

            # 2. Inspect container state & HostConfig memory
            tty = False
            inspect_resp = requests.get(f"{self.proxy_url}/containers/{cid}/json", timeout=self.timeout)
            if inspect_resp.status_code == 200:
                info = inspect_resp.json()
                tty = bool((info.get("Config") or {}).get("Tty"))
                state = info.get("State", {})
                host_config = info.get("HostConfig", {})

                result["status"] = state.get("Status", "unknown")
                # Docker keeps OOMKilled=true after a restart, so only a recent stop counts as a live OOM
                from app.infra_detector import _age_seconds, RECENT_SECONDS
                result["oom_killed"] = bool(state.get("OOMKilled", False)) and _age_seconds(state.get("FinishedAt")) < RECENT_SECONDS
                result["exit_code"] = state.get("ExitCode", 0)
                result["restart_count"] = info.get("RestartCount", 0)

                mem_bytes = host_config.get("Memory", 0)
                result["current_memory_limit_mb"] = mem_bytes // (1024 * 1024) if mem_bytes > 0 else 0  # 0 = unlimited, never invent a limit

            # 3. Check for OOMKilled / Crash
            if result["oom_killed"]:   # Docker's own OOMKilled flag (recent stop only); a bare exit 137 falls through to CRASH_LOOP below
                result["diagnosis"] = "OOM_KILLED"
            elif result["status"] == "restarting" or (result["status"] in ("exited", "dead") and result["exit_code"] != 0):
                result["diagnosis"] = "CRASH_LOOP"   # a running container with old restarts is NOT a crash loop

            # 4. Fetch recent stderr logs for crash signature
            logs_url = f"{self.proxy_url}/containers/{cid}/logs?stdout=1&stderr=1&tail=50"
            logs_resp = requests.get(logs_url, timeout=self.timeout)
            if logs_resp.status_code == 200:
                from app.infra_detector import decode_logs, mask
                log_text = mask(decode_logs(logs_resp.content, tty))
                # an old OOM line in the tail of a healthy, running container must not trigger a memory increase
                if result["status"] != "running" and (
                        "OutOfMemoryError" in log_text or "Out of memory: Killed process" in log_text):
                    result["diagnosis"] = "OOM_KILLED"
                # Keep last 500 characters
                result["crash_log_snippet"] = log_text[-500:] if log_text else None

        except Exception as e:
            logger.warning("Error inspecting container for '%s': %s", service_name, e)

        return result


if __name__ == "__main__":
    from app.infra_detector import InfraDetector

    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
    agent = DiagnosticAgent()
    logger.info("Diagnostic Agent daemon initialized, connected to %s", agent.proxy_url)
    try:
        InfraDetector().run_forever()
    except KeyboardInterrupt:
        logger.info("Diagnostic Agent shutting down")
