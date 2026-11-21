"""
Infrastructure detector (runs in the `diagnostic-agent` container).
Polls the read-only docker-proxy and reports OOM kills, crash loops, unhealthy containers and sustained memory
pressure to ingestion-core as INFRA findings. It never mutates anything.
"""
import json
import logging
import os
import re
import time
from collections import defaultdict, deque
from datetime import datetime, timezone

import requests

logger = logging.getLogger("orion.infra_detector")

PROTECTED_PROJECTS = {p.strip() for p in os.getenv("ORION_PROTECTED_COMPOSE_PROJECTS", "orion").split(",") if p.strip()}
USER_STOP_CODES = {0, 143}  # clean exit / SIGTERM from `docker stop`
STACK_STOP_CODES = {0, 137, 143, 255}  # what EVERY container gets when the daemon / the laptop / `compose down` stops the whole stack
RECENT_SECONDS = int(os.getenv("INFRA_RECENT_SECONDS", "900"))   # how long a stop still counts as a live OOM / crash
JWT_RE = re.compile(r"eyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]{5,}")
URL_CREDS_RE = re.compile(r"(?i)([a-z][a-z0-9+.-]*://)([^/\s:@]+):([^@\s/]+)@")
KV_RE = re.compile(r"""(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|authorization)["']?\s*[=:]\s*["']?)(?:(?:Bearer|Basic)\s+)?[^\s,;"'}]+""")
CLI_RE = re.compile(r"(?i)(--?[\w-]*(?:password|secret|token|api-?key)\s+)\S+")
BEARER_RE = re.compile(r"(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}")
EMAIL_RE = re.compile(r"[\w.+-]+@[\w-]+(?:\.[\w-]+)+")

# log error detection (no tracing needed)
def _safe_regex(var: str):
    """A user-supplied regex from the environment; an invalid one is reported and ignored instead of crashing the detector."""
    raw = os.getenv(var) or ""
    if not raw:
        return None
    try:
        re.compile(raw)
        return raw
    except re.error as e:
        logger.warning("%s is not a valid regex (%s): ignored", var, e)
        return None

_LOG_ERR = r"\b(?:ERROR|FATAL|CRITICAL|SEVERE|PANIC)\b|Traceback \(most recent call last\)|[\w.$]+(?:Exception|Error)\b[:\s]"
if (os.getenv("INFRA_LOG_WARN") or "false").lower() == "true":
    _LOG_ERR += r"|\bWARN(?:ING)?\b"                       # opt-in: WARN lines become LOW findings
_extra = _safe_regex("INFRA_LOG_EXTRA")                    # e.g.  HTTP/1\.1" 5\d\d   (access-log 5xx)
if _extra:
    _LOG_ERR += "|(?:" + _extra + ")"
LOG_ERR_RE = re.compile(_LOG_ERR)

_ignore = _safe_regex("INFRA_LOG_IGNORE")                  # e.g.  /wyvrn/|GET /health
LOG_IGNORE_RE = re.compile(r"SyntaxWarning|DeprecationWarning|FutureWarning|ResourceWarning|UserWarning"
                           + ("|(?:" + _ignore + ")" if _ignore else ""))
LOG_CONT_RE = re.compile(r"^(?:\s+|Caused by:|\.\.\. \d+ more|[\w.$]+(?:Exception|Error)\b)")
EXC_RE = re.compile(r"([\w.$]+(?:Exception|Error))")
NOISE_RE = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|0x[0-9a-fA-F]+|\d+")

def _env_keys(var: str, defaults: list) -> list:
    extra = [k.strip() for k in (os.getenv(var) or "").split(",") if k.strip()]
    return extra + defaults          # your own field names are tried first

# a name may be a dotted path into nested objects, e.g. "error.stack_trace"
LEVEL_KEYS = _env_keys("INFRA_LOG_JSON_LEVEL", ["level", "levelname", "severity", "log.level", "log_level", "lvl"])
MSG_KEYS = _env_keys("INFRA_LOG_JSON_MSG", ["message", "msg", "event", "text", "body"])
LOGGER_KEYS = _env_keys("INFRA_LOG_JSON_LOGGER", ["logger_name", "logger", "name", "log.logger", "caller"])
STACK_KEYS = _env_keys("INFRA_LOG_JSON_STACK", ["stack_trace", "stacktrace", "exception", "exc_info",
                                               "error.stack_trace", "error.stack", "stack", "traceback"])

def _pick(d: dict, keys: list):
    for k in keys:
        v = d.get(k)
        if v is None and "." in k:
            v = d
            for part in k.split("."):
                v = v.get(part) if isinstance(v, dict) else None
                if v is None:
                    break
        if v not in (None, "", [], {}):
            return v
    return ""

JSON_MAX_LINES = int(os.getenv("INFRA_LOG_JSON_MAX_LINES") or "2000")
JSON_MAX_BYTES = int(os.getenv("INFRA_LOG_JSON_MAX_BYTES") or "200000")

def _object_end(lines: list, i: int):
    """Index of the line where the JSON object that starts on lines[i] closes, or None.
    Counts braces outside of strings, so indentation does not matter. JSON strings never span lines."""
    depth, size = 0, 0
    for j in range(i, min(len(lines), i + JSON_MAX_LINES)):
        size += len(lines[j]) + 1
        if size > JSON_MAX_BYTES:
            return None
        in_str = esc = False
        for ch in lines[j]:
            if in_str:
                if esc:
                    esc = False
                elif ch == "\\":
                    esc = True
                elif ch == '"':
                    in_str = False
            elif ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return j
    return None

def _parse_json_at(lines: list, i: int):
    """(dict, next_index) when lines[i] starts a JSON object, on one line or pretty-printed over several; else (None, i)."""
    if not lines[i].lstrip().startswith("{"):
        return None, i
    end = _object_end(lines, i)
    if end is None:
        return None, i
    try:
        d = json.loads("\n".join(lines[i:end + 1]))
    except ValueError:
        return None, i
    return (d, end + 1) if isinstance(d, dict) else (None, i)

def _json_level(v) -> str:
    if isinstance(v, (int, float)):                        # pino / bunyan numeric levels
        return "FATAL" if v >= 60 else "ERROR" if v >= 50 else "WARN" if v >= 40 else "INFO"
    s = str(v or "").upper()
    return {"ERR": "ERROR", "SEVERE": "ERROR", "WARNING": "WARN", "PANIC": "FATAL", "ALERT": "FATAL", "EMERGENCY": "FATAL"}.get(s, s)

def flatten_json_logs(text: str) -> str:
    """Turns JSON logs (one object per line OR pretty-printed over several lines: Spring logstash, pino, zap, structlog,
    python-json-logger, ECS) into plain lines, so the same error grouping works for every format.
    Non-JSON lines pass through untouched."""
    lines = text.splitlines()
    out = []
    i = 0
    while i < len(lines):
        d, nxt = _parse_json_at(lines, i)
        if d is None:
            out.append(lines[i])
            i += 1
            continue
        i = nxt
        level = _json_level(_pick(d, LEVEL_KEYS))
        msg = _pick(d, MSG_KEYS)
        who = _pick(d, LOGGER_KEYS)
        stack = _pick(d, STACK_KEYS)
        if not stack and level in ("ERROR", "FATAL"):
            stack = d.get("error") or ""
        if isinstance(stack, (dict, list)):
            stack = json.dumps(stack)
        out.append(f"{level} {who} {msg}".strip())
        if stack:
            out.extend(str(stack).splitlines())
    return "\n".join(out)

def log_severity(blk: dict) -> str:
    if blk["exc"] or "Traceback" in blk["text"]:
        return "HIGH"
    if re.search(r"\bWARN", blk["head"]) and not re.search(r"\b(?:ERROR|FATAL|CRITICAL|SEVERE|PANIC)\b", blk["text"]):
        return "LOW"
    return "MEDIUM"

def error_blocks(text: str, max_blocks: int = 5) -> list:
    """Groups the log into error blocks (message + stack trace) and de-duplicates them by normalised signature."""
    lines = [l[:300] for l in flatten_json_logs(text).splitlines()]
    found: dict = {}
    i = 0
    while i < len(lines):
        if not LOG_ERR_RE.search(lines[i]) or LOG_IGNORE_RE.search(lines[i]):
            i += 1
            continue
        j = i + 1
        while j < len(lines) and j - i < 40 and LOG_CONT_RE.match(lines[j]):
            j += 1
        if lines[i].lstrip().startswith("Traceback") and j < len(lines):
            j += 1   # python prints the exception on the line after the frames
        block = lines[i:j]
        i = j
        head = next((l for l in block if EXC_RE.search(l)), block[0]).strip()
        m = EXC_RE.search(head)
        sig = NOISE_RE.sub("#", head)[:200]
        e = found.setdefault(sig, {"sig": sig, "exc": m.group(1) if m else None, "head": head,
                                   "text": "\n".join(block), "count": 0})
        e["count"] += 1
    return list(found.values())[:max_blocks]

def mask(text: str, limit: int = 1500) -> str:
    text = (text or "")[-8000:]   # bounded regex work; the tail is what matters in logs
    text = JWT_RE.sub("<jwt>", text)
    text = URL_CREDS_RE.sub(r"\1<redacted>@", text)
    text = KV_RE.sub(r"\1<redacted>", text)
    text = CLI_RE.sub(r"\1<redacted>", text)
    text = BEARER_RE.sub(r"\1 <redacted>", text)
    text = EMAIL_RE.sub("<email>", text)
    return text[-limit:]

def decode_logs(raw: bytes, tty: bool) -> str:
    """Docker multiplexes stdout/stderr with 8-byte frame headers unless the container has a TTY."""
    if tty:
        return raw.decode("utf-8", errors="replace")
    out, i = [], 0
    while i + 8 <= len(raw):
        if raw[i] in (0, 1, 2) and raw[i + 1:i + 4] == b"\x00\x00\x00":
            size = int.from_bytes(raw[i + 4:i + 8], "big")
            out.append(raw[i + 8:i + 8 + size].decode("utf-8", errors="replace"))
            i += 8 + size
        else:
            return raw.decode("utf-8", errors="replace")
    return "".join(out)

TS_RE = re.compile(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?Z? ")

def _ts_ns(date: str, frac) -> int:
    dt = datetime.strptime(date, "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc)
    return int(dt.timestamp()) * 10**9 + int((frac or "0").ljust(9, "0")[:9])

def drop_seen(text: str, last_ns):
    """Input: log text whose lines start with a runtime timestamp (Docker timestamps=1, kubectl timestamps=true).
    Returns (text without timestamps and without lines at or before last_ns, newest timestamp in ns or last_ns)."""
    out, newest = [], last_ns or 0
    for line in text.splitlines():
        m = TS_RE.match(line)
        if not m:
            out.append(line)
            continue
        ts = _ts_ns(m.group(1), m.group(2))
        if last_ns is not None and ts <= last_ns:
            continue
        newest = max(newest, ts)
        out.append(line[m.end():])
    return "\n".join(out), (newest or last_ns)

CLOCK_SKEW = int(os.getenv("INFRA_LOG_CLOCK_SKEW_SECONDS") or "30")

def sane_cursor(last_ns, now_s: float):
    """A saved cursor that is further in the future than the allowed skew means the clock went backwards:
    drop it, so new lines are re-read (maybe duplicated) rather than skipped."""
    if last_ns is not None and last_ns > int((now_s + CLOCK_SKEW) * 10**9):
        logger.warning("Log cursor is in the future (clock went backwards?): re-reading recent lines")
        return None
    return last_ns

def _norm_project(name) -> str:
    """Compose lower-cases project names and drops characters it does not allow: compare both sides the same way."""
    return re.sub(r"[^a-z0-9_-]", "", str(name or "").lower())

def _age_seconds(ts: str) -> float:
    try:
        dt = datetime.strptime((ts or "")[:19], "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc)
        return (datetime.now(timezone.utc) - dt).total_seconds()
    except Exception:
        return float("inf")

class InfraDetector:
    def __init__(self):
        self.docker = os.getenv("DOCKER_PROXY_URL", "http://docker-proxy:2375").rstrip("/")
        self.ingest_url = os.getenv("INGESTION_CORE_BASE", "http://ingestion-core:8080").rstrip("/") + "/api/internal/findings/infra"
        self.secret = os.getenv("ORION_INTERNAL_SHARED_SECRET", "")
        self.interval = int(os.getenv("INFRA_SCAN_INTERVAL_SECONDS", "30"))
        self.mem_pct = float(os.getenv("INFRA_MEMORY_PERCENT", "90"))
        self.mem_samples = int(os.getenv("INFRA_MEMORY_SUSTAINED_SAMPLES", "3"))
        self.restart_threshold = int(os.getenv("INFRA_RESTART_THRESHOLD", "3"))
        self.restart_window = int(os.getenv("INFRA_RESTART_WINDOW_SECONDS", "600"))
        self.cpu_pct = float(os.getenv("INFRA_CPU_THROTTLE_PERCENT", "25"))
        self.cpu_samples = int(os.getenv("INFRA_CPU_SUSTAINED_SAMPLES", "3"))
        self.timeout = float(os.getenv("DOCKER_PROXY_TIMEOUT_SECONDS", "5"))
        self.session = requests.Session()
        self._mem = defaultdict(lambda: deque(maxlen=10))
        self._restarts = defaultdict(lambda: deque(maxlen=60))
        self._cpu = defaultdict(lambda: deque(maxlen=10))   # per scan: % of CPU periods that were throttled
        self._cpu_prev: dict = {}                            # last (periods, throttled_periods) per container
        self.log_scan = os.getenv("INFRA_LOG_SCAN", "true").lower() == "true"
        self.only_registered = os.getenv("INFRA_ONLY_REGISTERED", "true").lower() == "true"
        self.projects_url = os.getenv("INGESTION_CORE_BASE", "http://ingestion-core:8080").rstrip("/") + "/api/internal/findings/monitored-projects"
        self._log_since: dict = {}
        self._registered = (0.0, None)
        if not self.secret:
            logger.error("ORION_INTERNAL_SHARED_SECRET is empty: findings will be rejected by ingestion-core")

    # docker helpers
    def _get(self, path: str, params: dict | None = None):
        r = self.session.get(f"{self.docker}{path}", params=params, timeout=self.timeout)
        r.raise_for_status()
        return r

    def _log_tail(self, cid: str, tty: bool) -> str:
        try:
            raw = self._get(f"/containers/{cid}/logs", {"stdout": 1, "stderr": 1, "tail": 40}).content
            return mask(decode_logs(raw, tty))
        except Exception:
            return ""

    def _memory_mb(self, cid: str, stats: dict | None = None):
        s = stats if stats is not None else self._get(f"/containers/{cid}/stats", {"stream": "false", "one-shot": "true"}).json()
        ms = s.get("memory_stats", {})
        stats = ms.get("stats", {})
        cache = stats.get("inactive_file", stats.get("total_inactive_file", stats.get("cache", 0)))
        used = max(0, ms.get("usage", 0) - cache) / 1048576
        return used, ms.get("limit", 0) / 1048576

    # main loop
    def run_forever(self):
        logger.info("Infra detector started (interval=%ss, proxy=%s)", self.interval, self.docker)
        while True:
            try:
                self.scan_once()
            except Exception as e:
                logger.warning("Infra scan failed: %s", e)
            time.sleep(self.interval)

    def _registered_projects(self, now: float):
        """Compose projects registered in ORION (cached 30 s). None = could not be read."""
        ts, cached = self._registered
        if now - ts < 30:
            return cached
        try:
            r = self.session.get(self.projects_url, timeout=self.timeout, headers={"X-Orion-Internal-Secret": self.secret})
            r.raise_for_status()
            cached = {_norm_project(n) for n in r.json()}
        except Exception as e:
            logger.warning("Could not read the registered projects (%s): skipping this scan, ORION never guesses", e)
            cached = None
        self._registered = (now, cached)
        return cached

    def _scan_logs(self, cid: str, service: str, name: str, tty: bool, base: dict, now: float):
        last = sane_cursor(self._log_since.get(cid), now)   # newest line already seen, in ns (None after a clock jump back)
        since = int(last // 10**9) if last else int(now) - min(RECENT_SECONDS, 300)   # first look: only the last minutes
        try:
            raw = self._get(f"/containers/{cid}/logs",
                            {"stdout": 1, "stderr": 1, "since": since, "tail": 500, "timestamps": 1}).content
        except Exception:
            return
        text, newest = drop_seen(decode_logs(raw, tty), last)
        self._log_since[cid] = newest or last or int(now * 10**9)   # only NEW lines next time, so old errors can auto-resolve
        for blk in error_blocks(text):
            head = mask(blk["head"], 200)
            self._report("LOG_ERROR", log_severity(blk), service, f"{name}::{blk['sig'][:160]}",
                         f"{service}: {head[:140]}",
                         f"'{name}' logged {blk['count']} error(s) since the last scan. First line: {head}",
                         {**base, "logTail": mask(blk["text"], 1500), "logStack": mask(blk["text"], 6000),
                          "errorCount": blk["count"], "exceptionType": blk["exc"]})

    def scan_once(self):
        now = time.time()
        containers = self._get("/containers/json", {"all": "1"}).json()
        live = {c.get("Id") for c in containers}
        for history in (self._mem, self._restarts, self._log_since, self._cpu, self._cpu_prev):   # forget containers that no longer exist
            for cid in [k for k in history if k not in live]:
                del history[cid]
        registered = self._registered_projects(now)
        stopped = self._stopped_stacks(containers)
        for c in containers:
            labels = c.get("Labels") or {}
            project = labels.get("com.docker.compose.project")
            if project in PROTECTED_PROJECTS:
                continue  # never analyse or touch ORION's own stack
            if self.only_registered and (registered is None or _norm_project(project) not in registered):
                continue  # not a connected app (or the registry is unreachable): never guess
            try:
                self._inspect(c, labels, now, project in stopped)
            except Exception as e:
                logger.warning("Inspect failed for %s: %s", c.get("Id", "")[:12], e)
        try:
            self._check_dependencies(containers, registered)
        except Exception as e:
            logger.warning("Dependency check failed: %s", e)

    @staticmethod
    def _exit_code(c: dict):
        m = re.search(r"Exited \((\d+)\)", c.get("Status") or "")
        return int(m.group(1)) if m else None

    @classmethod
    def _stopped_stacks(cls, containers: list) -> set:
        """Compose projects whose containers are ALL down with a "the daemon / laptop / compose down stopped me" exit code.
        That is one event, not N crashes. A crashed container next to running ones, or a one-container project, never qualifies."""
        groups = defaultdict(list)
        for c in containers:
            p = (c.get("Labels") or {}).get("com.docker.compose.project")
            if p:
                groups[p].append(c)
        stopped = set()
        for project, group in groups.items():
            if len(group) < 2 or any(c.get("State") in ("running", "restarting", "paused") for c in group):
                continue
            codes = [cls._exit_code(c) for c in group if c.get("State") == "exited"]
            if codes and all(code in STACK_STOP_CODES for code in codes):
                stopped.add(project)
        return stopped

    @staticmethod
    def _dependency_problem(c: dict):
        """Why this container cannot serve as a dependency right now, or None. Exit code 0 is treated as a finished job."""
        state, status = c.get("State"), c.get("Status") or ""
        if state in ("restarting", "dead", "paused"):
            return state
        if state == "exited":
            m = re.search(r"Exited \((\d+)\)", status)
            code = int(m.group(1)) if m else 0
            return f"stopped (exit code {code})" if code else None
        if state == "running" and "(unhealthy)" in status:
            return "unhealthy"
        return None

    def _check_dependencies(self, containers: list, registered):
        by_service = defaultdict(list)
        for c in containers:
            l = c.get("Labels") or {}
            p, s = l.get("com.docker.compose.project"), l.get("com.docker.compose.service")
            if p and s:
                by_service[(p, s)].append(c)
        for (project, service), group in by_service.items():
            if project in PROTECTED_PROJECTS:
                continue
            if self.only_registered and registered is not None and _norm_project(project) not in registered:
                continue
            if not any(c.get("State") == "running" for c in group):
                continue   # a stopped service is reported by the crash / exit checks
            raw = (group[0].get("Labels") or {}).get("com.docker.compose.depends_on") or ""
            for part in (x for x in raw.split(",") if x):
                dep, _, rest = part.partition(":")
                cond = rest.split(":")[0] or "service_started"
                if cond == "service_completed_successfully":
                    continue
                replicas = by_service.get((project, dep))
                if not replicas:
                    continue   # profile-disabled or external: not our call
                problems = [self._dependency_problem(r) for r in replicas]
                if all(problems):
                    self._report("DEPENDENCY_DOWN", "HIGH", service, f"{project}/{service}->{dep}",
                                 f"{service} is running but its dependency {dep} is {problems[0]}",
                                 f"'{service}' depends on '{dep}' ({cond}), which is currently {problems[0]}. "
                                 f"Requests that need {dep} fail until it is back.",
                                 {"dependency": dep, "dependencyState": problems[0], "condition": cond,
                                  "composeProject": project})

    def _inspect(self, c: dict, labels: dict, now: float, stack_stopped: bool = False):
        cid = c["Id"]
        info = self._get(f"/containers/{cid}/json").json()
        state, host, cfg = info.get("State", {}), info.get("HostConfig", {}), info.get("Config", {})
        name = (info.get("Name") or "").lstrip("/") or cid[:12]
        service = labels.get("com.docker.compose.service") or name   # remediation matches on this label
        status = state.get("Status", "unknown")
        exit_code = int(state.get("ExitCode") or 0)
        restarts = int(info.get("RestartCount") or 0)
        policy = (host.get("RestartPolicy") or {}).get("Name") or ""
        limit_mb = int((host.get("Memory") or 0) // 1048576)
        tty = bool(cfg.get("Tty"))
        base = {"containerName": name, "containerId": cid[:12], "image": cfg.get("Image"), "exitCode": exit_code,
                "restartCount": restarts, "memLimitMb": limit_mb, "composeProject": labels.get("com.docker.compose.project")}

        # 1) OOM kill (Docker keeps the flag after a restart: only a recent stop is a live finding)
        if state.get("OOMKilled") and _age_seconds(state.get("FinishedAt")) < RECENT_SECONDS:
            where = f"its memory limit ({limit_mb} MB)" if limit_mb else "the host's available memory"
            self._report("OOM_KILLED", "CRITICAL", service, name, f"{service} was OOM-killed",
                         f"Container '{name}' was killed because it exceeded {where}.",
                         {**base, "logTail": self._log_tail(cid, tty)})
            return

        # 2) crash loop / crash (user-initiated stops are ignored)
        hist = self._restarts[cid]
        hist.append((now, restarts))
        while hist and now - hist[0][0] > self.restart_window:
            hist.popleft()
        recent = restarts - hist[0][1] if restarts >= hist[0][1] else restarts
        looping = status == "restarting" or recent >= self.restart_threshold
        user_stopped = exit_code in USER_STOP_CODES or (exit_code == 137 and policy in ("", "no"))
        crashed = (status == "exited" and not user_stopped and not stack_stopped
                   and _age_seconds(state.get("FinishedAt")) < RECENT_SECONDS)
        if looping or crashed:
            sev = "CRITICAL" if recent >= 2 * self.restart_threshold else "HIGH"
            title = f"{service} keeps restarting" if looping else f"{service} exited with code {exit_code}"
            self._report("CRASH_LOOP", sev, service, name, title,
                         f"'{name}' restarted {recent} time(s) in the last {self.restart_window // 60} min (status={status}, exit code {exit_code}).",
                         {**base, "logTail": self._log_tail(cid, tty)})

        # 3) failing healthcheck (a stopped container keeps its last health status forever: ignore it)
        health = state.get("Health") or {}
        if status == "running" and health.get("Status") == "unhealthy":
            last = (health.get("Log") or [{}])[-1]
            self._report("UNHEALTHY_CONTAINER", "HIGH", service, name, f"{service} is unhealthy",
                         f"The healthcheck of '{name}' has failed {health.get('FailingStreak', 0)} time(s) in a row.",
                         {**base, "healthOutput": mask(last.get("Output", "")), "logTail": self._log_tail(cid, tty)})

        # 3b) errors in the logs of a RUNNING container (the Hibernate "no Session" / missing psycopg case)
        if self.log_scan and status == "running":
            self._scan_logs(cid, service, name, tty, base, now)

        # 4) sustained memory pressure / CPU throttling (only meaningful when a limit is set); one stats call feeds both
        nano, quota, period = int(host.get("NanoCpus") or 0), int(host.get("CpuQuota") or 0), int(host.get("CpuPeriod") or 0)
        cpu_limit = round(nano / 1e9, 2) if nano else (round(quota / period, 2) if quota > 0 and period > 0 else 0)
        stats = None
        if status == "running" and (limit_mb > 0 or cpu_limit > 0):
            stats = self._get(f"/containers/{cid}/stats", {"stream": "false", "one-shot": "true"}).json()
        if stats is not None and cpu_limit > 0:
            self._check_cpu(cid, service, name, base, stats, cpu_limit)
        if stats is not None and limit_mb > 0:
            used, limit = self._memory_mb(cid, stats)
            if limit > 0:
                pct = used / limit * 100
                h = self._mem[cid]
                h.append(pct)
                if len(h) >= self.mem_samples and min(list(h)[-self.mem_samples:]) >= self.mem_pct:
                    self._report("MEMORY_PRESSURE", "HIGH" if pct >= 97 else "MEDIUM", service, name,
                                 f"{service} is using {pct:.0f}% of its memory limit",
                                 f"'{name}' has stayed above {self.mem_pct:.0f}% of its {limit_mb} MB limit for {self.mem_samples} consecutive scans.",
                                 {**base, "memUsageMb": round(used), "memLimitMb": round(limit), "memPercent": round(pct, 1),
                                  "logTail": self._log_tail(cid, tty)})

    def _check_cpu(self, cid: str, service: str, name: str, base: dict, stats: dict, cpu_limit: float):
        """% of CPU periods in which the cgroup was throttled, judged over several scans. Idle scans give no verdict."""
        t = (stats.get("cpu_stats") or {}).get("throttling_data") or {}
        periods, throttled = int(t.get("periods") or 0), int(t.get("throttled_periods") or 0)
        prev = self._cpu_prev.get(cid)
        self._cpu_prev[cid] = (periods, throttled)
        if prev is None or periods < prev[0]:      # first sample, or the counters restarted with the container
            self._cpu[cid].clear()
            return
        d_periods = periods - prev[0]
        if d_periods <= 0:                          # nothing ran since the last scan
            return
        h = self._cpu[cid]
        h.append((throttled - prev[1]) * 100.0 / d_periods)
        if len(h) >= self.cpu_samples and min(list(h)[-self.cpu_samples:]) >= self.cpu_pct:
            pct = h[-1]
            self._report("CPU_THROTTLING", "HIGH" if pct >= 60 else "MEDIUM", service, name,
                         f"{service} is CPU-throttled ({pct:.0f}% of periods)",
                         f"'{name}' used its whole CPU quota ({cpu_limit} core(s)) in at least {self.cpu_pct:.0f}% of the CPU periods "
                         f"for {self.cpu_samples} consecutive scans: requests slow down although the host may be idle.",
                         {**base, "cpuLimit": cpu_limit, "throttledPercent": round(pct, 1)})

    def _report(self, ftype, severity, service, resource, title, summary, evidence):
        payload = {"type": ftype, "severity": severity, "service": service, "resource": resource,
                   "title": title, "summary": summary, "evidence": evidence}
        try:
            r = self.session.post(self.ingest_url, json=payload, timeout=self.timeout,
                                  headers={"X-Orion-Internal-Secret": self.secret})
            if r.status_code >= 300:
                logger.warning("ingestion-core rejected %s for %s: %s %s", ftype, service, r.status_code, r.text[:200])
        except Exception as e:
            logger.warning("Could not report %s for %s: %s", ftype, service, e)
